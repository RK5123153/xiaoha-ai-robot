package com.quanxiaoha.xiaohaairobot.support;

import com.quanxiaoha.xiaohaairobot.config.CustomerServiceProperties;
import com.quanxiaoha.xiaohaairobot.config.ModelCatalogProperties;
import lombok.extern.slf4j.Slf4j;
import org.springframework.ai.document.Document;
import org.springframework.ai.embedding.EmbeddingRequest;
import org.springframework.ai.embedding.EmbeddingResponse;
import org.springframework.ai.openai.OpenAiEmbeddingModel;
import org.springframework.ai.openai.OpenAiEmbeddingOptions;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.List;

/**
 * <b>OpenAI 兼容协议</b>的 embedding 客户端 —— 阿里云百炼走这个。
 *
 * <p>⚠️ <b>底层是 Spring AI 的 {@link OpenAiEmbeddingModel}</b>,不自己写 HTTP:
 * 请求拼装、响应解析、超时、重试(SDK 自带指数退避)、错误类型全都有现成的,
 * 自己搓一遍只会再写出一堆边界 bug(而且少了重试,厂商抖一下整份文件就失败)。
 *
 * <p>百炼的兼容端点({@code /compatible-mode/v1/embeddings})完全按 OpenAI 的格式来:
 * 请求 {@code {"model":…,"input":[…],"dimensions":N}},响应 {@code {"data":[{"index":0,"embedding":[…]}]}}。
 *
 * <p>⚠️ <b>百炼没有 MiniMax 那个 {@code type=db/query} 参数</b>:MiniMax 会区分
 * 「入库文档」和「用户查询」两种编码方式,百炼不区分 —— 都是同一种向量空间。
 * 所以 {@link #embedQuery(String)} 在这里就是 {@link #embed(List)}。
 *
 * <p>⚠️ <b>百炼的 {@code dimensions} 只允许 64/128/256/512/768/1024</b>(实测传 1536 报
 * {@code dimension for embedding is invalid})。而 MiniMax 的 embo-01 固定 1536 维、连参数都不认。
 * <b>换 provider 就得换数据库列的维度</b> —— 应用启动时会核对这一点(见 {@code VectorStoreDimensionCheck})。
 *
 * <p>⚠️ <b>单请求最多 10 条</b>(实测):11 条直接 400({@code batch size is invalid})。
 * 这里靠 {@link MaxItemsBatchingStrategy} 切成几批发,配置写错了也不会让整份文件失败。
 */
@Component
@ConditionalOnProperty(prefix = "app.customer-service.embedding", name = "provider",
        havingValue = "bailian", matchIfMissing = true)
@Slf4j
public class OpenAiCompatibleEmbeddingClient implements EmbeddingClient {

    /**
     * 百炼单请求最多几条文本 —— <b>实测 10 条是上限,11 条直接 400</b>。
     *
     * <p>⚠️ 这是百炼的<b>协议级限制</b>,不是我们本地配置出来的 —— 换厂商实现时这个数也要跟着换。
     */
    private static final int MAX_BATCH_SIZE = 10;

    /** Spring AI 的 OpenAI embedding 模型(底层是 OpenAI 官方 Java SDK) */
    private final OpenAiEmbeddingModel model;

    /**
     * 本客户端实际生效的选项(模型 / 维度 / 地址 / key)。
     *
     * <p>⚠️ <b>它是「事实来源」</b>:向量库那边调过来时传的是「空 options」,
     * 而空的 {@code OpenAiEmbeddingOptions} 自带 OpenAI 的默认模型
     * ({@code text-embedding-ada-002})—— 一 merge 就把我们配的百炼模型冲掉了。
     */
    private final OpenAiEmbeddingOptions options;

    /** 批处理策略(按厂商的单请求条数上限切批) */
    private final MaxItemsBatchingStrategy batchingStrategy;

    /** 配置 */
    private final CustomerServiceProperties.Embedding props;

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
        if (key == null || key.isBlank()) {
            throw new IllegalStateException(
                    "没有可用的 embedding API key:配 app.customer-service.embedding.api-key,或者配 app.models."
                            + this.props.getProvider() + ".api-key"
                            + "(本机开发:把 key 写在 src/main/resources/application-local.yml 里,"
                            + "启动用 dev,local 两个 profile —— 版本库里不放真 key)");
        }

        // ⚠️ 建模型的写法和项目里 ChatModelRegistry 一致(同一个 OpenAI 兼容入口)
        OpenAiEmbeddingOptions options = OpenAiEmbeddingOptions.builder()
                .apiKey(key)
                .baseUrl(this.props.getBaseUrl())
                .model(this.props.getModel())
                // ⚠️ 显式带上维度:不同模型支持的维度范围不一样(百炼只到 1024),
                //    靠服务端默认的话,换个模型就悄悄换了维度,插库时才炸。
                .dimensions(this.props.getDimensions())
                .build();
        this.options = options;

        this.model = OpenAiEmbeddingModel.builder()
                .options(options)
                .build();
        this.batchingStrategy = new MaxItemsBatchingStrategy(MAX_BATCH_SIZE);
        log.info("[embedding] 使用百炼向量化:model={} baseUrl={} 维度={} 单请求上限={} 条",
                this.props.getModel(), this.props.getBaseUrl(), this.props.getDimensions(), MAX_BATCH_SIZE);
    }

    @Override
    public List<float[]> embed(List<String> texts) {
        if (texts == null || texts.isEmpty()) {
            return List.of();
        }
        List<Document> documents = new ArrayList<>(texts.size());
        for (String text : texts) {
            documents.add(new Document((text == null) ? "" : text));
        }
        // ⚠️ 走带 BatchingStrategy 的重载:框架默认实现是一个请求发全部,会撞厂商的条数上限
        List<float[]> vectors = model.embed(documents, options, batchingStrategy);
        if (vectors.size() != texts.size()) {
            throw new EmbeddingException("向量条数对不上(要 " + texts.size() + " 条,实际 " + vectors.size() + " 条)");
        }
        checkDimensions(vectors);
        log.info("[embedding] 向量化完成 {} 条,model={},维度={}", vectors.size(), model(), dimensions());
        return vectors;
    }

    @Override
    public List<float[]> embedQuery(String question) {
        // ⚠️ 百炼不区分「查询」和「文档」—— 没有 MiniMax 那个 type 参数,
        //    两种文本用的是同一个向量空间,这里就是普通向量化。
        return embed((question == null) ? List.of() : List.of(question));
    }

    @Override
    public float[] embed(Document document) {
        return model.embed(document);
    }

    @Override
    public EmbeddingResponse call(EmbeddingRequest request) {
        // ⚠️ <b>只取请求里的文本,选项一律用我们自己的</b>:
        //    向量库那边调过来时传的是「空 options」,而空的 OpenAiEmbeddingOptions
        //    自带 OpenAI 的默认模型(text-embedding-ada-002)和 null 超时 ——
        //    框架那边一 merge 就把它们冲掉了:模型变成 OpenAI 的(百炼会报模型不存在),
        //    超时也退回默认值。
        //    模型 / 维度 / 地址 / key 一律以本类的配置为准(那是应用侧唯一的事实来源)。
        try {
            return model.call(new EmbeddingRequest(request.getInstructions(), options));
        } catch (RuntimeException e) {
            // ⚠️ 统一成自己的异常类型:上层只认 EmbeddingException(要分「上游挂了」和「参数不对」)
            throw new EmbeddingException("调用 embedding 接口失败:" + e.getMessage(), null, e);
        }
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

    /**
     * 核对上游返回的维度 —— 对不上就别往下走了。
     *
     * <p>⚠️ 插进数据库会报 {@code expected N dimensions, not M},在这儿报错至少能说清楚
     * 是模型换了还是配置没跟上。
     */
    private void checkDimensions(List<float[]> vectors) {
        for (float[] vector : vectors) {
            if (vector.length != props.getDimensions()) {
                throw new EmbeddingException("向量维度对不上:配置 " + props.getDimensions()
                        + " 维,上游实际返回 " + vector.length + " 维"
                        + "(换了 embedding 模型的话,数据库的 t_vector_store.embedding 列也得改维度)");
            }
        }
    }
}
