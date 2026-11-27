package com.quanxiaoha.xiaohaairobot.support;

import org.springframework.ai.document.Document;
import org.springframework.ai.embedding.Embedding;
import org.springframework.ai.embedding.EmbeddingRequest;
import org.springframework.ai.embedding.EmbeddingResponse;

import java.util.ArrayList;
import java.util.List;

/**
 * 桩 embedding 客户端 —— 测试用,不碰网络、不烧钱。
 *
 * <p>同样的文本永远得到同样的向量(用文本的 hash 当种子),
 * 这样「用内容本身去查」的距离是 0(稳命中)、「用别的内容去查」的距离很远(稳被阈值挡掉)——
 * 不用碰网络就能验阈值。
 *
 * <p>⚠️ 它实现的是 {@link EmbeddingClient}(也就是 Spring AI 的 {@code EmbeddingModel}),
 * 所以能直接喂给 {@code PgVectorStore} ✓。
 */
public class StubEmbeddingClient implements EmbeddingClient {

    /** 向量维度 */
    private final int dimensions;

    /** 故意抛异常时用 */
    private final boolean fail;

    public StubEmbeddingClient(int dimensions) {
        this(dimensions, false);
    }

    public StubEmbeddingClient(int dimensions, boolean fail) {
        this.dimensions = dimensions;
        this.fail = fail;
    }

    @Override
    public List<float[]> embed(List<String> texts) {
        if (fail) {
            throw new EmbeddingException("桩:故意失败");
        }
        List<float[]> result = new ArrayList<>(texts.size());
        for (String text : texts) {
            float[] vector = new float[dimensions];
            // ⚠️ 向量的形状是刻意设计的,好让「相似 / 不相似」的距离稳定可预期:
            //    一个公共的小分量(0.1)+ 一个各自的主方向(1.0)
            //    → 同一段文本:两次算出来完全一样(距离 0)
            //    → 不同文本:夹角几乎 90 度(距离 ≈ 0.99),阈值测试才不会被随机噪声带偏
            int seed = (text == null) ? 0 : text.hashCode();
            vector[0] = 0.1f;
            vector[Math.floorMod(seed, dimensions - 1) + 1] = 1.0f;
            result.add(vector);
        }
        return result;
    }

    @Override
    public List<float[]> embedQuery(String question) {
        return embed((question == null) ? List.of() : List.of(question));
    }

    @Override
    public float[] embed(Document document) {
        List<float[]> vectors = embed(List.of(document.getText()));
        return vectors.isEmpty() ? new float[0] : vectors.get(0);
    }

    @Override
    public EmbeddingResponse call(EmbeddingRequest request) {
        List<float[]> vectors = embed(request.getInstructions());
        List<Embedding> results = new ArrayList<>(vectors.size());
        for (int i = 0; i < vectors.size(); i++) {
            results.add(new Embedding(vectors.get(i), i));
        }
        return new EmbeddingResponse(results);
    }

    @Override
    public int dimensions() {
        return dimensions;
    }

    @Override
    public int maxBatchSize() {
        // 桩没有厂商限制
        return Integer.MAX_VALUE;
    }

    @Override
    public String model() {
        return "stub-model";
    }
}
