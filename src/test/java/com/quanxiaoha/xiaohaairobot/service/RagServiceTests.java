package com.quanxiaoha.xiaohaairobot.service;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.quanxiaoha.xiaohaairobot.MybatisTestSupport;
import com.quanxiaoha.xiaohaairobot.config.CustomerServiceProperties;
import com.quanxiaoha.xiaohaairobot.domain.dos.AiCustomerServiceMdStorageDO;
import com.quanxiaoha.xiaohaairobot.domain.dos.VectorStoreDO;
import com.quanxiaoha.xiaohaairobot.domain.mapper.AiCustomerServiceMdStorageMapper;
import com.quanxiaoha.xiaohaairobot.domain.mapper.VectorStoreMapper;
import com.quanxiaoha.xiaohaairobot.model.vo.customer.RagHitVO;
import com.quanxiaoha.xiaohaairobot.support.EmbeddingClient;
import com.quanxiaoha.xiaohaairobot.utils.JsonUtil;
import org.apache.ibatis.session.SqlSession;
import org.apache.ibatis.session.SqlSessionFactory;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * {@link RagService} 的集成测试 —— 连的是真 PostgreSQL,embedding 用桩。
 *
 * <p>重点验两件事:
 * <ul>
 *   <li>检索能命中(向量距离算得对);</li>
 *   <li><b>距离阈值真的把不相关的挡掉了</b> —— 这是 RAG 质量的命门:
 *       不相关的知识块喂给模型,它会拿它当依据编答案。</li>
 * </ul>
 */
class RagServiceTests {

    /** 向量维度 —— 必须和数据库列一致(百炼 text-embedding-v3 是 1024 维) */
    private static final int DIMENSIONS = 1024;

    private static SqlSessionFactory factory;

    /** 本次测试造出来的文件 id */
    private Long mdStorageId;

    @BeforeAll
    static void setUp() throws Exception {
        factory = MybatisTestSupport.sessionFactory();
    }

    @AfterEach
    void cleanUp() {
        if (mdStorageId == null) {
            return;
        }
        try (SqlSession session = factory.openSession()) {
            session.getMapper(VectorStoreMapper.class).deleteByMdStorageId(mdStorageId);
            session.getMapper(AiCustomerServiceMdStorageMapper.class).deleteById(mdStorageId);
            session.commit();
        } finally {
            mdStorageId = null;
        }
    }

    /**
     * 桩 embedding —— 同样的文本永远得到同样的向量。
     *
     * <p>这样「用内容本身去查」的距离是 0(稳命中),
     * 「用别的内容去查」的距离很远(稳被阈值挡掉)—— 不用碰网络就能验阈值。
     */
    private static class StubEmbeddingClient implements EmbeddingClient {
        @Override
        public List<float[]> embed(List<String> texts) {
            List<float[]> result = new java.util.ArrayList<>(texts.size());
            for (String text : texts) {
                float[] vector = new float[DIMENSIONS];
                int seed = (text == null) ? 0 : text.hashCode();
                for (int i = 0; i < vector.length; i++) {
                    vector[i] = (float) Math.sin(seed + i) * 0.1f;
                }
                result.add(vector);
            }
            return result;
        }

        @Override
        public List<float[]> embedQuery(String question) {
            return embed(List.of(question));
        }

        @Override
        public int dimensions() {
            return DIMENSIONS;
        }

        @Override
        public String model() {
            return "stub-model";
        }
    }

    /** 造一条文件 + 它的向量(模拟已完成的向量化) */
    private void seedVector(String content) {
        try (SqlSession session = factory.openSession()) {
            AiCustomerServiceMdStorageDO record = AiCustomerServiceMdStorageDO.builder()
                    .originalFileName("知识.md")
                    .newFileName("kb.md")
                    .filePath("kb.md")
                    .fileSize((long) content.length())
                    .fileHash("hash-" + java.util.UUID.randomUUID())
                    .status(AiCustomerServiceMdStorageMapper.STATUS_COMPLETED)
                    .deleted(false)
                    .build();
            session.getMapper(AiCustomerServiceMdStorageMapper.class).insert(record);
            session.commit();
            mdStorageId = record.getId();

            // 直接写一条向量(维度 = DIMENSIONS,内容就是 content)
            float[] vector = new StubEmbeddingClient().embed(List.of(content)).get(0);
            StringBuilder literal = new StringBuilder("[");
            for (int i = 0; i < vector.length; i++) {
                if (i > 0) {
                    literal.append(',');
                }
                literal.append(vector[i]);
            }
            literal.append(']');
            // ⚠️ 用 JsonUtil 拼载荷,别手写 JSON 字符串:
            //    正文里有换行符,手拼进 JSON 字符串里就是「字符串里出现裸换行」→ 解析失败
            java.util.Map<String, Object> row = new java.util.LinkedHashMap<>();
            row.put("chunkIndex", 0);
            row.put("content", content);
            row.put("metadata", java.util.Map.of());
            row.put("embedding", literal.toString());
            row.put("tokenCount", 10);
            session.getMapper(VectorStoreMapper.class).insertBatch(mdStorageId, "stub-model",
                    JsonUtil.toJsonString(java.util.List.of(row)));
            session.commit();
        }
    }

    @Test
    @DisplayName("检索 → 命中并且距离很小")
    void searchHits() {
        String content = "常见问题 > 退款政策是什么？\n购买后 7 天内可以无理由退款。";
        seedVector(content);
        try (SqlSession session = factory.openSession()) {
            CustomerServiceProperties properties = new CustomerServiceProperties();
            properties.getVectorize().setTopK(5);
            properties.getVectorize().setMaxDistance(0.85);
            RagService ragService = new RagService(
                    session.getMapper(VectorStoreMapper.class),
                    new StubEmbeddingClient(),
                    properties);

            // 用同样的文本去查 → 距离 0 → 稳命中
            List<RagHitVO> hits = ragService.search(content, null, 5);
            assertFalse(hits.isEmpty(), "同样的内容应该命中");
            assertTrue(hits.get(0).getDistance() < 0.01, "同样的内容距离应该接近 0,实际 " + hits.get(0).getDistance());
        }
    }

    @Test
    @DisplayName("不相关的问题 → 全部被距离阈值挡掉(一条都不喂给模型)")
    void irrelevantHitsFilteredOut() {
        String content = "常见问题 > 退款政策是什么？\n购买后 7 天内可以无理由退款。";
        seedVector(content);
        try (SqlSession session = factory.openSession()) {
            CustomerServiceProperties properties = new CustomerServiceProperties();
            properties.getVectorize().setTopK(5);
            properties.getVectorize().setMaxDistance(0.85);
            RagService ragService = new RagService(
                    session.getMapper(VectorStoreMapper.class),
                    new StubEmbeddingClient(),
                    properties);

            List<RagHitVO> hits = ragService.search("北京今天天气怎么样", null, 5);
            assertTrue(hits.isEmpty(), "不相关的问题不该有命中,实际 " + hits.size() + " 条");
        }
    }

    @Test
    @DisplayName("阈值放宽 → 不相关的问题也能命中(证明是阈值挡的,不是检索本身)")
    void relaxedThresholdLetsItThrough() {
        String content = "常见问题 > 退款政策是什么？\n购买后 7 天内可以无理由退款。";
        seedVector(content);
        try (SqlSession session = factory.openSession()) {
            CustomerServiceProperties properties = new CustomerServiceProperties();
            properties.getVectorize().setTopK(5);
            // 阈值放到 2.0(余弦距离最大就是 2.0)→ 什么都不挡
            properties.getVectorize().setMaxDistance(2.0);
            RagService ragService = new RagService(
                    session.getMapper(VectorStoreMapper.class),
                    new StubEmbeddingClient(),
                    properties);

            List<RagHitVO> hits = ragService.search("北京今天天气怎么样", null, 5);
            assertFalse(hits.isEmpty(), "阈值放宽后应该能命中 —— 说明确实是阈值在挡");
        }
    }
}
