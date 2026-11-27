package com.quanxiaoha.xiaohaairobot.support;

import com.fasterxml.jackson.databind.JsonNode;
import com.quanxiaoha.xiaohaairobot.config.CustomerServiceProperties;
import com.quanxiaoha.xiaohaairobot.config.ModelCatalogProperties;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.http.MediaType;
import org.springframework.http.client.JdkClientHttpRequestFactory;
import org.springframework.stereotype.Component;
import org.springframework.web.client.RestClient;

import java.net.http.HttpClient;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * <b>OpenAI 兼容协议</b>的 embedding 客户端 —— 阿里云百炼走这个。
 *
 * <p>百炼的兼容端点({@code /compatible-mode/v1/embeddings})完全按 OpenAI 的格式来:
 * 请求 {@code {"model":…,"input":[…],"dimensions":N}},响应 {@code {"data":[{"index":0,"embedding":[…]}]}}。
 * 实测它容忍 {@code encoding_format} / {@code user} 这些 OpenAI 附加字段,也会原样报出
 * OpenAI 风格的错误({@code {"error":{"message":…,"type":…,"code":…}}})。
 *
 * <p>⚠️ <b>百炼没有 MiniMax 那个 {@code type=db/query} 参数</b>:MiniMax 会区分
 * 「入库文档」和「用户查询」两种编码方式,百炼不区分 —— 都是同一种向量空间。
 * 所以 {@link #embedQuery(String)} 在这里就是 {@link #embed(List)}。
 *
 * <p>⚠️ <b>百炼的 {@code dimensions} 只允许 64/128/256/512/768/1024</b>(实测传 1536 报
 * {@code dimension for embedding is invalid})。而 MiniMax 的 embo-01 固定 1536 维、连参数都不认。
 * <b>换 provider 就得换数据库列的维度</b> —— 应用启动时会核对这一点(见 {@code VectorStoreDimensionCheck})。
 */
@Component
@ConditionalOnProperty(prefix = "app.customer-service.embedding", name = "provider",
        havingValue = "bailian", matchIfMissing = true)
public class OpenAiCompatibleEmbeddingClient implements EmbeddingClient {

    private static final Logger log = LoggerFactory.getLogger(OpenAiCompatibleEmbeddingClient.class);

    /** 复用的 HTTP 客户端(每次调用新建一个 = 每次新建一个连接池) */
    private final RestClient restClient;

    /** 配置 */
    private final CustomerServiceProperties.Embedding props;

    /** 实际用的 key */
    private final String apiKey;

    public OpenAiCompatibleEmbeddingClient(CustomerServiceProperties properties, ModelCatalogProperties catalog) {
        this.props = properties.getEmbedding();
        // ⚠️ 没单独配 embedding 的 key → 借 app.models.<provider>.api-key。
        //    (注意方向:是「embedding 没配就借 chat 的」,反过来绝不成立 ——
        //     配给向量的 key 不许拿去调聊天模型。)
        String key = this.props.getApiKey();
        if ((key == null || key.isBlank()) && catalog != null) {
            ModelCatalogProperties.ProviderConfig cfg = catalog.getModels().get(this.props.getProvider());
            if (cfg != null && cfg.getApiKey() != null && !cfg.getApiKey().isBlank()) {
                key = cfg.getApiKey();
            }
        }
        this.apiKey = key;

        HttpClient httpClient = HttpClient.newBuilder()
                .connectTimeout(Duration.ofSeconds(10))
                .build();
        JdkClientHttpRequestFactory factory = new JdkClientHttpRequestFactory(httpClient);
        factory.setReadTimeout(Duration.ofSeconds(props.getTimeoutSeconds()));
        this.restClient = RestClient.builder()
                .baseUrl(props.getBaseUrl())
                .defaultHeader("Authorization", "Bearer " + apiKey)
                .requestFactory(factory)
                .build();
    }

    @Override
    public List<float[]> embed(List<String> texts) {
        if (texts == null || texts.isEmpty()) {
            return List.of();
        }
        List<String> payloadTexts = new ArrayList<>(texts.size());
        for (String text : texts) {
            payloadTexts.add((text == null) ? "" : text);
        }

        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("model", props.getModel());
        payload.put("input", payloadTexts);
        // ⚠️ 显式带上维度:不同模型支持的维度范围不一样(百炼只到 1024),
        //    靠服务端默认的话,换个模型就悄悄换了维度,插库时才炸。
        payload.put("dimensions", props.getDimensions());

        String raw;
        try {
            raw = restClient.post()
                    .uri("/embeddings")
                    .contentType(MediaType.APPLICATION_JSON)
                    .body(payload)
                    .retrieve()
                    .body(String.class);
        } catch (RuntimeException e) {
            throw new EmbeddingException("调用 embedding 接口失败:" + e.getMessage(), null, e);
        }
        if (raw == null || raw.isBlank()) {
            throw new EmbeddingException("embedding 接口返回空响应");
        }

        JsonNode resp = JsonSupport.readTree(raw);
        if (resp == null) {
            throw new EmbeddingException("embedding 接口响应不是合法 JSON");
        }

        // ⚠️ OpenAI 风格的错误体:{"error":{"message":…,"type":…,"code":…}}
        JsonNode error = resp.path("error");
        if (!error.isMissingNode() && !error.isNull()) {
            String message = error.path("message").asText("");
            String type = error.path("type").asText("");
            String code = error.path("code").asText("");
            log.warn("[embedding] 上游返回失败 type={} code={} msg={}", type, code, message);
            throw new EmbeddingException("embedding 接口失败(" + (type.isEmpty() ? code : type) + "):" + message);
        }

        JsonNode data = resp.path("data");
        if (!data.isArray() || data.size() != payloadTexts.size()) {
            throw new EmbeddingException("embedding 接口返回的向量条数不对(要 "
                    + payloadTexts.size() + " 条,实际 " + (data.isArray() ? data.size() : 0) + " 条)");
        }

        List<float[]> result = new ArrayList<>(data.size());
        for (JsonNode node : data) {
            float[] vector = toFloatArray(node.path("embedding"));
            if (vector.length != props.getDimensions()) {
                // ⚠️ 维度对不上就别往下走了:插进数据库会报 "expected N dimensions, not M",
                //    在这儿报错至少能说清楚是模型换了还是配置没跟上。
                throw new EmbeddingException("向量维度对不上:配置 " + props.getDimensions()
                        + " 维,上游实际返回 " + vector.length + " 维"
                        + "(换了 embedding 模型的话,数据库的 t_vector_store.embedding 列也得改维度)");
            }
            result.add(vector);
        }
        log.info("[embedding] 向量化完成 {} 条,model={},维度={}", result.size(), props.getModel(), props.getDimensions());
        return result;
    }

    @Override
    public List<float[]> embedQuery(String question) {
        // ⚠️ 百炼不区分「查询」和「文档」—— 没有 MiniMax 那个 type 参数,
        //    两种文本用的是同一个向量空间,这里就是普通向量化。
        return embed((question == null) ? List.of() : List.of(question));
    }

    @Override
    public int dimensions() {
        return props.getDimensions();
    }

    @Override
    public String model() {
        return props.getModel();
    }

    /** JSON 数字数组 → float[] */
    private static float[] toFloatArray(JsonNode node) {
        if (!node.isArray()) {
            throw new EmbeddingException("向量不是数组");
        }
        float[] vector = new float[node.size()];
        for (int i = 0; i < vector.length; i++) {
            vector[i] = (float) node.get(i).asDouble();
        }
        return vector;
    }
}
