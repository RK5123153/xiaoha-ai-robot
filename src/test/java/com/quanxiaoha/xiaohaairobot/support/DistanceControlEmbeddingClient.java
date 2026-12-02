package com.quanxiaoha.xiaohaairobot.support;

import org.springframework.ai.document.Document;
import org.springframework.ai.embedding.Embedding;
import org.springframework.ai.embedding.EmbeddingRequest;
import org.springframework.ai.embedding.EmbeddingResponse;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * 「距离可控」的桩 embedding —— 测试用,不碰网络、不烧钱。
 *
 * <p>为什么不用 {@link StubEmbeddingClient}:它只有两种结果 ——
 * 同一段文本距离 0,别的文本距离约 0.99。而<b>检索的门槛规则测的正是「几个相近的距离」</b>:
 * 相对门槛(跟「这次最好的那条」比差多少)、同节去重(同一小节的块排在一起)——
 * 距离只有 0 和 0.99 两个值时,这两条规则根本没法验。
 *
 * <p>⚠️ <b>向量是怎么构造的</b>:每个文本按「相似度」s 摆到单位球面上:
 * {@code (s, √(1-s²), 0, 0…)}。查询向量固定是 {@code (1, 0, 0…)} ——
 * 于是<b>它和某个块的余弦距离正好是 {@code 1 - s}</b>:
 * <pre>
 *   注册 s=0.95 → 距离 0.05
 *   注册 s=0.60 → 距离 0.40
 *   注册 s=0.20 → 距离 0.80
 * </pre>
 * 想验哪条门槛,就把距离摆到门槛附近。
 */
public class DistanceControlEmbeddingClient implements EmbeddingClient {

    /** 向量维度 */
    private final int dimensions;

    /** 文本 → 相似度(和查询向量的相似度) */
    private final Map<String, Double> similarityByText = new HashMap<>();

    /** 没登记过的文本用这个相似度(默认 = 离得很远) */
    private double defaultSimilarity;

    public DistanceControlEmbeddingClient(int dimensions) {
        this.dimensions = dimensions;
        this.defaultSimilarity = 0.1D;
    }

    /**
     * 登记一个文本的相似度 —— 距离 = 1 - 相似度。
     *
     * @param text       文本
     * @param similarity 相似度(0~1;越大越像查询)
     * @return 自己(方便链式调用)
     */
    public DistanceControlEmbeddingClient register(String text, double similarity) {
        similarityByText.put(text, similarity);
        return this;
    }

    /**
     * 把某个文本摆成「查询的方向」—— 它和别人的距离正好是 {@code 1 - 相似度}。
     *
     * <p>⚠️ <b>为什么要有这一步</b>:PgVectorStore 检索时调的是
     * {@code embeddingModel.embed(query)}(走 {@code call} 那条路),
     * 和写入时的 {@code embed(List<Document>)} <b>不是同一个入口</b> ——
     * 但本桩只按「文本」区分,分不出哪个是查询。
     * 所以测试里把**问题本身**登记成相似度 1.0(距离 0 的那条),
     * 块的距离就正好是「1 - 块登记的相似度」。
     *
     * @param text 查询文本
     * @return 自己(方便链式调用)
     */
    public DistanceControlEmbeddingClient asReference(String text) {
        return register(text, 1.0D);
    }

    /** 没登记过的文本的距离(默认 0.9 —— 离得很远) */
    public DistanceControlEmbeddingClient defaultSimilarity(double similarity) {
        this.defaultSimilarity = similarity;
        return this;
    }

    @Override
    public List<float[]> embed(List<String> texts) {
        List<float[]> result = new ArrayList<>(texts.size());
        for (String text : texts) {
            result.add(vectorOf(similarityByText.getOrDefault(text, defaultSimilarity)));
        }
        return result;
    }

    @Override
    public List<float[]> embedQuery(String question) {
        // 查询向量固定在 (1, 0, 0…) —— 和所有块的距离都是「1 - 相似度」
        float[] vector = new float[dimensions];
        vector[0] = 1.0f;
        return List.of(vector);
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
        return Integer.MAX_VALUE;
    }

    @Override
    public String model() {
        return "distance-control-model";
    }

    /** 相似度 → 单位向量 */
    private float[] vectorOf(double similarity) {
        float[] vector = new float[dimensions];
        double s = Math.clamp(similarity, 0.0D, 1.0D);
        vector[0] = (float) s;
        vector[1] = (float) Math.sqrt(Math.max(0.0D, 1.0D - s * s));
        return vector;
    }
}
