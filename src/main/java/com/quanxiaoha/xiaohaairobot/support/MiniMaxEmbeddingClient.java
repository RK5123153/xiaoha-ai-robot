package com.quanxiaoha.xiaohaairobot.support;

import com.fasterxml.jackson.databind.JsonNode;
import com.quanxiaoha.xiaohaairobot.config.CustomerServiceProperties;
import com.quanxiaoha.xiaohaairobot.config.ModelCatalogProperties;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.ai.document.Document;
import org.springframework.ai.embedding.Embedding;
import org.springframework.ai.embedding.EmbeddingRequest;
import org.springframework.ai.embedding.EmbeddingResponse;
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
 * MiniMax 原生 embedding 客户端 —— 走 {@code POST {base-url}/v1/embeddings}。
 *
 * <p>⚠️ <b>MiniMax 的 embedding 接口不是 OpenAI 兼容的</b>,两个地方都不一样:
 * <ul>
 *   <li><b>请求</b>:正文叫 {@code texts}(数组),不是 OpenAI 的 {@code input};
 *       传 {@code input} 会报 {@code status_code=2013 invalid params, binding: expr_path=texts,
 *       cause=missing required parameter}(实测)。</li>
 *   <li><b>响应</b>:向量在 {@code vectors}(二维数组)里,不是 OpenAI 的 {@code data[].embedding}。</li>
 * </ul>
 * 所以 Spring AI 的 {@code OpenAiEmbeddingModel} 用不了,只能自己写客户端
 * (和项目里 {@code TtsClient} / {@code VideoClient} 一个套路)。
 *
 * <p>⚠️ <b>HTTP 200 ≠ 成功</b>:业务失败在 {@code base_resp.status_code} 里(0 才算成功),
 * 和 MiniMax 的其它接口一个毛病。
 *
 * <p>⚠️ <b>{@code embo-01} 固定 1536 维,不支持降维</b>(实测传 {@code dimensions=1024} 还是 1536),
 * 而且厂商只有这一个 embedding 模型 —— 换模型 = 换维度 = 改数据库列。
 *
 * <p>⚠️ <b>默认不走这个</b>:项目的向量模型默认用阿里云百炼(见
 * {@code OpenAiCompatibleEmbeddingClient}),要切回 MiniMax 把
 * {@code app.customer-service.embedding.provider} 改成 {@code minimax} 就行 ——
 * 但记得连带把 {@code t_vector_store.embedding} 的列维度改回 {@code vector(1536)}
 * (应用启动时会核对,对不上直接启动失败)。
 */
@Component
@ConditionalOnProperty(prefix = "app.customer-service.embedding", name = "provider", havingValue = "minimax")
public class MiniMaxEmbeddingClient implements EmbeddingClient {

    private static final Logger log = LoggerFactory.getLogger(MiniMaxEmbeddingClient.class);

    /**
     * MiniMax 单次请求最多几条文本 —— <b>实测 256 条是上限之内</b>(比百炼宽松得多)。
     *
     * <p>⚠️ 各厂商上限不一样:百炼 10 条、MiniMax 256 条。实现里按这个数自动切批,
     * 调用方(切块→向量化那条链路)不用关心。
     */
    private static final int MAX_BATCH_SIZE = 256;

    /** 复用的 HTTP 客户端(每次调用新建一个 = 每次新建一个连接池) */
    private final RestClient restClient;

    /** 配置 */
    private final CustomerServiceProperties.Embedding props;

    /** 实际用的 key(可能是 embedding 自己配的,也可能是借 provider 的) */
    private final String apiKey;

    /** 批处理策略(按厂商的单请求条数上限切批) */
    private final MaxItemsBatchingStrategy batchingStrategy;

    public MiniMaxEmbeddingClient(CustomerServiceProperties properties, ModelCatalogProperties catalog) {
        this.props = properties.getEmbedding();
        // ⚠️ 没单独配 embedding 的 key → 借 app.models.<provider>.api-key
        //    (MiniMax 的聊天和 embedding 是同一把 key,别在两个地方维护同一个值)
        String apiKey = this.props.getApiKey();
        if ((apiKey == null || apiKey.isBlank()) && catalog != null) {
            ModelCatalogProperties.ProviderConfig cfg = catalog.getModels().get(this.props.getProvider());
            if (cfg != null && cfg.getApiKey() != null && !cfg.getApiKey().isBlank()) {
                apiKey = cfg.getApiKey();
            }
        }
        this.apiKey = apiKey;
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
        this.batchingStrategy = new MaxItemsBatchingStrategy(MAX_BATCH_SIZE);
    }

    @Override
    public List<float[]> embed(List<String> texts) {
        if (texts == null || texts.isEmpty()) {
            return List.of();
        }
        // ⚠️ 超上限就自己切开,分几次请求(各厂商上限不一样:百炼 10 条、MiniMax 256 条)。
        //    调用方不知道各家厂商的上限是几,配置写大了也不该让整份文件失败。
        int max = batchingStrategy.maxItems();
        if (texts.size() <= max) {
            return embed(texts, "db");
        }
        List<float[]> all = new ArrayList<>(texts.size());
        for (int from = 0; from < texts.size(); from += max) {
            int to = Math.min(texts.size(), from + max);
            all.addAll(embed(new ArrayList<>(texts.subList(from, to)), "db"));
        }
        log.info("[embedding] {} 条超过单次上限 {},已切成 {} 批请求", texts.size(), max,
                (texts.size() + max - 1) / max);
        return all;
    }

    @Override
    public List<float[]> embedQuery(String question) {
        // ⚠️ type=query:厂商对「用户查询」和「入库文档」用不同的编码方式
        return embed((question == null) ? List.of() : List.of(question), "query");
    }

    /**
     * ⚠️ <b>覆盖框架的默认实现</b>:{@code EmbeddingModel#embed(String)} 默认会包成
     * {@code Document} 走 {@code embed(Document)},那样就是「入库文档」的编码方式(type=db)。
     * 而向量库检索用户问题走的正是 {@code embed(String)} —— 这里必须用 type=query,
     * 否则用户查询和入库文档不在同一个向量空间里,检索效果打折。
     */
    @Override
    public float[] embed(String text) {
        List<float[]> vectors = embed((text == null) ? List.of() : List.of(text), "query");
        return vectors.isEmpty() ? new float[0] : vectors.get(0);
    }

    /** 入库文档 → type=db */
    @Override
    public float[] embed(Document document) {
        List<float[]> vectors = embed(List.of(document.getText()), "db");
        return vectors.isEmpty() ? new float[0] : vectors.get(0);
    }

    @Override
    public EmbeddingResponse call(EmbeddingRequest request) {
        List<float[]> vectors = embed(request.getInstructions(), "db");
        List<Embedding> results = new ArrayList<>(vectors.size());
        for (int i = 0; i < vectors.size(); i++) {
            results.add(new Embedding(vectors.get(i), i));
        }
        return new EmbeddingResponse(results);
    }

    /**
     * @param texts 要向量化的文本
     * @param type  {@code db}=入库文档 / {@code query}=用户查询
     */
    private List<float[]> embed(List<String> texts, String type) {
        if (texts == null || texts.isEmpty()) {
            return List.of();
        }
        // 空串也照样送过去(条数必须和入参一一对应,否则下面的维度校验会错位);要滤请在调用方做
        List<String> payloadTexts = new ArrayList<>(texts.size());
        for (String text : texts) {
            payloadTexts.add((text == null) ? "" : text);
        }

        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("model", props.getModel());
        // ⚠️ 是 texts 不是 input
        payload.put("texts", payloadTexts);
        payload.put("type", type);

        String raw;
        try {
            raw = restClient.post()
                    .uri("/v1/embeddings")
                    .contentType(MediaType.APPLICATION_JSON)
                    .body(payload)
                    .retrieve()
                    .body(String.class);
        }
        catch (RuntimeException e) {
            throw new EmbeddingException("调用 MiniMax embedding 失败:" + e.getMessage(), null, e);
        }
        if (raw == null || raw.isBlank()) {
            throw new EmbeddingException("MiniMax embedding 返回空响应");
        }

        JsonNode resp = JsonSupport.readTree(raw);
        if (resp == null) {
            throw new EmbeddingException("MiniMax embedding 响应不是合法 JSON");
        }

        // ⚠️ HTTP 200 不代表成功 —— 业务失败在 base_resp.status_code 里
        JsonNode baseResp = resp.path("base_resp");
        int statusCode = baseResp.path("status_code").asInt(-1);
        if (statusCode != 0) {
            String msg = baseResp.path("status_msg").asText("");
            log.warn("[embedding] 上游返回失败 statusCode={} msg={} model={}", statusCode, msg, props.getModel());
            throw new EmbeddingException("MiniMax embedding 失败(status=" + statusCode + "):" + msg, statusCode);
        }

        JsonNode vectors = resp.path("vectors");
        if (!vectors.isArray() || vectors.size() != payloadTexts.size()) {
            throw new EmbeddingException("MiniMax embedding 返回的向量条数不对(要 "
                    + payloadTexts.size() + " 条,实际 " + vectors.size() + " 条)");
        }

        List<float[]> result = new ArrayList<>(vectors.size());
        for (JsonNode node : vectors) {
            float[] vector = toFloatArray(node);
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
    public int dimensions() {
        return props.getDimensions();
    }

    @Override
    public int maxBatchSize() {
        return MAX_BATCH_SIZE;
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
