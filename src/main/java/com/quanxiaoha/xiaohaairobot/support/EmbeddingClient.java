package com.quanxiaoha.xiaohaairobot.support;

import java.util.List;

/**
 * 向量化(embedding)能力的抽象 —— RAG 检索链路只认这个接口,不认具体厂商。
 *
 * <p>⚠️ <b>为什么要抽象一层</b>:向量维度是<b>写死在数据库列上</b>的
 * ({@code t_vector_store.embedding vector(1536)}),换个 embedding 模型往往就得改列的维度。
 * 把厂商协议关在这个接口后面,换厂商时只要改配置 + 改列,业务代码一行不用动。
 *
 * <p>实现见 {@link MiniMaxEmbeddingClient}。
 */
public interface EmbeddingClient {

    /**
     * 把一批文本变成向量。
     *
     * @param texts 要向量化的文本(不能为空;空串会被过滤掉)
     * @return 和入参<b>一一对应</b>的向量(顺序不变)
     * @throws EmbeddingException 调用失败(网络 / 鉴权 / 厂商报错)
     */
    List<float[]> embed(List<String> texts);

    /**
     * 把<b>一个</b>用户问题向量化 —— 检索侧用。
     *
     * <p>⚠️ <b>和 {@link #embed} 不是一回事</b>:MiniMax 的 embedding 接口有个 {@code type} 参数,
     * {@code db}=「这是入库的文档」、{@code query}=「这是用户查询」,厂商会用不同的方式编码这两类文本。
     * 拿「文档」的编码方式去编码用户问题,检索效果会打折。
     *
     * @param question 用户的问题
     * @return 一个向量
     */
    List<float[]> embedQuery(String question);

    /** 向量维度 —— 必须和 {@code t_vector_store.embedding} 列一致 */
    int dimensions();

    /** 实际用的模型 ID(记进 {@code t_vector_store.embedding_model} 列,便于溯源) */
    String model();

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
