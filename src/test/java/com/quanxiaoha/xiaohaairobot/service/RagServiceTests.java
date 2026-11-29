package com.quanxiaoha.xiaohaairobot.service;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.quanxiaoha.xiaohaairobot.MybatisTestSupport;
import com.quanxiaoha.xiaohaairobot.config.CustomerServiceProperties;
import com.quanxiaoha.xiaohaairobot.domain.dos.AiCustomerServiceMdStorageDO;
import com.quanxiaoha.xiaohaairobot.domain.mapper.AiCustomerServiceMdStorageMapper;
import com.quanxiaoha.xiaohaairobot.model.vo.customer.RagHitVO;
import com.quanxiaoha.xiaohaairobot.support.StubEmbeddingClient;
import com.quanxiaoha.xiaohaairobot.support.VectorStoreTestSupport;
import org.apache.ibatis.session.SqlSession;
import org.apache.ibatis.session.SqlSessionFactory;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.ai.document.Document;
import org.springframework.ai.vectorstore.pgvector.PgVectorStore;

import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * {@link RagService} 的集成测试 —— 连的是真 PostgreSQL + 真 PgVectorStore,embedding 用桩。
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

    /** 向量库(真 PgVectorStore,连真库) */
    private static PgVectorStore vectorStore;

    /** 本次测试造出来的文件 id */
    private Long mdStorageId;

    @BeforeAll
    static void setUp() throws Exception {
        // ⚠️ 先把测试向量表删掉:里面不能有上一次跑剩下来的东西
        //    (表结构也得跟着这次的维度重建 —— 生产表换了维度,老表就对不上了)
        VectorStoreTestSupport.dropTestTable();
        factory = MybatisTestSupport.sessionFactory();
        vectorStore = VectorStoreTestSupport.vectorStore(new StubEmbeddingClient(DIMENSIONS));
    }

    @AfterAll
    static void tearDown() {
        // ⚠️ 用完把测试向量表删掉 —— 不在用户的库里留东西
        VectorStoreTestSupport.dropTestTable();
    }

    @AfterEach
    void cleanUp() {
        if (mdStorageId == null) {
            return;
        }
        try (SqlSession session = factory.openSession()) {
            VectorStoreTestSupport.deleteByMdStorageId(vectorStore, mdStorageId);
            session.getMapper(AiCustomerServiceMdStorageMapper.class).deleteById(mdStorageId);
            session.commit();
        } finally {
            mdStorageId = null;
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

            // ⚠️ 走真的向量库写入(内部会调桩 embedding 向量化 + upsert)
            Map<String, Object> metadata = new HashMap<>();
            metadata.put("mdStorageId", mdStorageId);
            metadata.put("chunkIndex", 0);
            metadata.put("heading", "");
            metadata.put("originalFileName", "知识.md");
            metadata.put("embeddingModel", "stub-model");
            vectorStore.add(List.of(Document.builder()
                    .id(java.util.UUID.randomUUID().toString())
                    .text(content)
                    .metadata(metadata)
                    .build()));
        }
    }

    /** 造一个 RagService */
    private RagService ragService(SqlSession session, double maxDistance) {
        CustomerServiceProperties properties = new CustomerServiceProperties();
        properties.getVectorize().setTopK(5);
        properties.getVectorize().setMaxDistance(maxDistance);
        return new RagService(vectorStore,
                session.getMapper(AiCustomerServiceMdStorageMapper.class),
                properties);
    }

    @Test
    @DisplayName("检索 → 命中并且距离很小")
    void searchHits() {
        String content = "常见问题 > 退款政策是什么？\n购买后 7 天内可以无理由退款。";
        seedVector(content);
        try (SqlSession session = factory.openSession()) {
            RagService ragService = ragService(session, 0.85);

            // 用同样的文本去查 → 距离 0 → 稳命中
            List<RagHitVO> hits = ragService.search(content, null, 5);
            assertFalse(hits.isEmpty(), "同样的内容应该命中");
            assertTrue(hits.get(0).getDistance() < 0.01, "同样的内容距离应该接近 0,实际 " + hits.get(0).getDistance());
            assertEquals(mdStorageId, hits.get(0).getMdStorageId(), "命中要带上所属文件");
            assertEquals("知识.md", hits.get(0).getOriginalFileName(), "命中要带上来源文件名");
        }
    }

    @Test
    @DisplayName("不相关的问题 → 全部被距离阈值挡掉(一条都不喂给模型)")
    void irrelevantHitsFilteredOut() {
        String content = "常见问题 > 退款政策是什么？\n购买后 7 天内可以无理由退款。";
        seedVector(content);
        try (SqlSession session = factory.openSession()) {
            RagService ragService = ragService(session, 0.85);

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
            RagService ragService = ragService(session, 2.0);

            List<RagHitVO> hits = ragService.search("北京今天天气怎么样", null, 5);
            assertFalse(hits.isEmpty(), "阈值放宽后应该能命中 —— 说明确实是阈值在挡");
        }
    }

    @Test
    @DisplayName("文件被删了 → 它的向量不再参与检索(向量库不知道文件状态,得回文件表核对)")
    void deletedFileVectorsAreIgnored() {
        String content = "常见问题 > 退款政策是什么？\n购买后 7 天内可以无理由退款。";
        seedVector(content);
        try (SqlSession session = factory.openSession()) {
            // 先确认能命中
            assertFalse(ragService(session, 2.0).search(content, null, 5).isEmpty(), "先确认能命中");

            // 把文件软删掉
            session.getMapper(AiCustomerServiceMdStorageMapper.class)
                    .delete(new LambdaQueryWrapper<AiCustomerServiceMdStorageDO>()
                            .eq(AiCustomerServiceMdStorageDO::getId, mdStorageId));
            session.commit();

            List<RagHitVO> hits = ragService(session, 2.0).search(content, null, 5);
            // ⚠️ 断言的是「<b>这个文件</b>的向量不再出现」,不是「一条都不剩」:
            //    连的是开发库(和线上同一套数据),库里还躺着别的知识文件,
            //    它们的向量照样会被检索到 —— 那是正常的。
            assertTrue(hits.stream().noneMatch(hit -> mdStorageId.equals(hit.getMdStorageId())),
                    "文件都删了,它的向量不该再被检索出来,实际命中了 " + hits.size() + " 条");
        }
    }
}
