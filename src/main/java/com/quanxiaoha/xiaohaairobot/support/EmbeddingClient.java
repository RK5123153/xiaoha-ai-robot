package com.quanxiaoha.xiaohaairobot.support;

import org.springframework.ai.document.Document;
import org.springframework.ai.embedding.BatchingStrategy;
import org.springframework.ai.embedding.Embedding;
import org.springframework.ai.embedding.EmbeddingModel;
import org.springframework.ai.embedding.EmbeddingOptions;
import org.springframework.ai.embedding.EmbeddingRequest;
import org.springframework.ai.embedding.EmbeddingResponse;

import java.util.ArrayList;
import java.util.List;

/**
 * 向量化(embedding)能力的抽象 —— RAG 检索链路只认这个接口,不认具体厂商。
 *
 * <p>⚠️ <b>它 extends Spring AI 的 {@link EmbeddingModel}</b>:这一步很关键 ——
 * Spring AI 的 {@code PgVectorStore} 只认 {@code EmbeddingModel},我们自己的接口继承它之后,
 * 向量库那一层可以直接用我们的实现,不用再包一层适配器;
 * 以后换向量库(Redis / Milvus / ...)或者换厂商,业务代码一行都不用动。
 *
 * <p>⚠️ <b>向量维度是写死在数据库列上的</b>({@code t_vector_store.embedding vector(1024)}),
 * 换个 embedding 模型往往就得改列的维度 —— 应用启动时会核对这一点
 * (见 {@code VectorStoreDimensionCheck}),对不上直接启动失败。
 */
public interface EmbeddingClient extends EmbeddingModel {

    /**
     * 把一批文本变成向量。
     *
     * <p>⚠️ <b>覆盖框架的默认实现是有原因的</b>:框架默认把全部文本塞进<b>一个</b>请求,
     * 而厂商对单请求的条数有硬上限(百炼实测 10 条,11 条直接 400)。
     * 实现方必须自己按上限切成几批(见 {@link MaxItemsBatchingStrategy})。
     *
     * @param texts 要向量化的文本(不能为空;空串<b>不会</b>被过滤 —— 返回的向量和入参一一对应)
     * @return 和入参<b>一一对应</b>的向量(顺序不变)
     * @throws EmbeddingException 调用失败(网络 / 鉴权 / 厂商报错)
     */
    @Override
    List<float[]> embed(List<String> texts);

    /**
     * 把<b>一个</b>用户问题向量化 —— 检索侧用。
     *
     * <p>⚠️ 和 {@link #embed} 不是一回事:MiniMax 的 embedding 接口有个 {@code type} 参数,
     * {@code db}=「这是入库的文档」、{@code query}=「这是用户查询」,厂商会用不同的方式编码这两类文本。
     * 拿「文档」的编码方式去编码用户问题,检索效果会打折。
     *
     * @param question 用户的问题
     * @return 一个向量
     */
    List<float[]> embedQuery(String question);

    /**
     * <b>单次 HTTP 请求</b>厂商允许的最大条数。
     *
     * <p>⚠️ <b>这是厂商的硬上限,不是建议值</b>:超了直接被拒(百炼返回 HTTP 400),
     * 不是「截断」也不是「排队」—— 整个请求失败,这一批文本一条向量都拿不到。
     *
     * <p>实测(2026-11):阿里云百炼 {@code text-embedding-v3} <b>10 条</b>
     * (11 条就 400);MiniMax {@code embo-01} 至少 256 条。
     */
    int maxBatchSize();

    /**
     * 覆盖框架的默认实现 —— <b>在调用方给的批处理策略之外,再按厂商的条数上限切一刀</b>。
     *
     * <p>⚠️ 框架默认的实现只认传进来的那个策略(一般是按 token 数分的),
     * 而厂商卡的是<b>条数</b>:百炼单请求最多 10 条,11 条直接 400 ——
     * 整个请求失败,向量库那一层直接抛异常,那份知识库文件就废了。
     *
     * @param documents   要向量化的文档
     * @param options     向量化选项(模型、维度等)
     * @param strategy   调用方给的批处理策略;null = 不分批
     * @return 和入参一一对应的向量
     */
    @Override
    default List<float[]> embed(List<Document> documents, EmbeddingOptions options, BatchingStrategy strategy) {
        if (documents == null || documents.isEmpty()) {
            return List.of();
        }
        List<List<Document>> batches = (strategy == null)
                ? List.of(documents)
                : strategy.batch(documents);
        List<float[]> all = new ArrayList<>(documents.size());
        for (List<Document> batch : batches) {
            // ⚠️ 再按「单请求条数上限」切一刀
            for (List<Document> capped : new MaxItemsBatchingStrategy(maxBatchSize()).batch(batch)) {
                List<String> texts = new ArrayList<>(capped.size());
                for (Document document : capped) {
                    texts.add(getEmbeddingContent(document));
                }
                EmbeddingResponse response = call(new EmbeddingRequest(texts, options));
                for (Embedding embedding : response.getResults()) {
                    all.add(embedding.getOutput());
                }
            }
        }
        return all;
    }

    /** 实际用的模型 ID(记进 {@code t_vector_store.metadata.embeddingModel},便于溯源) */
    String model();

    /**
     * 向量维度 —— 必须和 {@code t_vector_store.embedding} 列一致。
     *
     * <p>⚠️ <b>必须覆盖框架的默认实现</b>:框架默认会拿一段探测文本<b>真的去调一次接口</b>来问维度,
     * 那是一次白花钱的网络请求,还会拖慢启动。
     */
    @Override
    int dimensions();

    /**
     * 向量化失败 —— 单独一个异常类型,让上层能区分「上游挂了」(502)和「参数不对」(400)。
     */
    class EmbeddingException extends RuntimeException {

        /** 上游的业务状态码(MiniMax 放在 base_resp.status_code 里;网络错误时为 null) */
        private final Integer upstreamStatus;

        public EmbeddingException(String message) {
            this(message, null, null);
        }

        public EmbeddingException(String message, Integer upstreamStatus) {
            this(message, upstreamStatus, null);
        }

        public EmbeddingException(String message, Integer upstreamStatus, Throwable cause) {
            super(message, cause);
            this.upstreamStatus = upstreamStatus;
        }

        public Integer getUpstreamStatus() {
            return upstreamStatus;
        }
    }
}
