package com.quanxiaoha.xiaohaairobot.service;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.quanxiaoha.xiaohaairobot.MybatisTestSupport;
import com.quanxiaoha.xiaohaairobot.config.CustomerServiceProperties;
import com.quanxiaoha.xiaohaairobot.domain.dos.AiCustomerServiceMdStorageDO;
import com.quanxiaoha.xiaohaairobot.domain.mapper.AiCustomerServiceMdStorageMapper;
import com.quanxiaoha.xiaohaairobot.model.vo.customer.RagHitVO;
import com.quanxiaoha.xiaohaairobot.support.DistanceControlEmbeddingClient;
import com.quanxiaoha.xiaohaairobot.support.KnowledgeBaseTestSupport;
import com.quanxiaoha.xiaohaairobot.support.KeywordChunkSearch;
import com.quanxiaoha.xiaohaairobot.support.StubEsChunkService;
import com.quanxiaoha.xiaohaairobot.support.StubRerankService;
import com.quanxiaoha.xiaohaairobot.support.VectorStoreTestSupport;
import org.apache.ibatis.session.SqlSession;
import org.apache.ibatis.session.SqlSessionFactory;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.ai.document.Document;
import org.springframework.ai.vectorstore.pgvector.PgVectorStore;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * {@link RagService} 的集成测试 —— 连的是真 PostgreSQL + 真 PgVectorStore,embedding 用桩。
 *
 * <p>重点验五件事:
 * <ul>
 *   <li>检索能命中(向量距离算得对);</li>
 *   <li><b>距离阈值真的把不相关的挡掉了</b> —— 这是 RAG 质量的命门:
 *       不相关的知识块喂给模型,它会拿它当依据编答案;</li>
 *   <li><b>相对门槛</b>(跟「这次最好的那条」比)能把「问不着的」那几块挡掉;</li>
 *   <li><b>同节去重</b> —— 一节长内容的几块不能把 top-k 占满;</li>
 *   <li><b>关键词召回</b>能把「型号 / 错误码」这种精确查询捞回来 ——
 *       光靠语义是捞不回来的(「A3052」和「A3053」的向量几乎重合)。</li>
 * </ul>
 *
 * <p>⚠️ embedding 用的是 {@link DistanceControlEmbeddingClient}:它能把每个块的
 * 「距离」摆到指定位置(距离 = 1 - 相似度),门槛规则才验得准。
 */
class RagServiceTests {

    /** 向量维度 —— 必须和数据库列一致(百炼 text-embedding-v3 是 1024 维) */
    private static final int DIMENSIONS = 1024;

    private static SqlSessionFactory factory;

    /** 本次测试造出来的文件 id(一个测试可能造好几份,收尾时要全清掉) */
    private final List<Long> seededFileIds = new ArrayList<>();

    /** 本次测试造出来的知识库 id(收尾时要清掉) */
    private final List<Long> seededKbIds = new ArrayList<>();

    /** 最后一份造出来的文件 id */
    private Long mdStorageId;

    /** 向量库(真 PgVectorStore,连真库) */
    private PgVectorStore vectorStore;

    /** embedding(距离可控) */
    private DistanceControlEmbeddingClient embedding;

    /** 关键词召回(查测试专用的向量表) */
    private KeywordChunkSearch keywordChunkSearch;

    /** ES 关键词召回(桩 —— 单测不许碰真的 ES) */
    private StubEsChunkService esChunkService;

    /** Rerank 精排(桩 —— 单测不许调厂商接口,那是按 token 计费的) */
    private StubRerankService rerankService;

    @BeforeAll
    static void setUpClass() throws Exception {
        factory = MybatisTestSupport.sessionFactory();
    }

    @BeforeEach
    void setUp() {
        // ⚠️ 先把测试向量表删掉:里面不能有上一次跑剩下来的东西
        //    (表结构也得跟着这次的维度重建 —— 生产表换了维度,老表就对不上了)
        VectorStoreTestSupport.dropTestTable();
        embedding = new DistanceControlEmbeddingClient(DIMENSIONS);
        vectorStore = VectorStoreTestSupport.vectorStore(embedding);
        keywordChunkSearch = new KeywordChunkSearch(MybatisTestSupport.dataSource(),
                VectorStoreTestSupport.TEST_TABLE_NAME);
        esChunkService = new StubEsChunkService();
        rerankService = new StubRerankService();
    }

    @AfterAll
    static void tearDownClass() {
        // ⚠️ 用完把测试向量表删掉 —— 不在用户的库里留东西
        VectorStoreTestSupport.dropTestTable();
    }

    @AfterEach
    void cleanUp() {
        if (!seededFileIds.isEmpty()) {
            try (SqlSession session = factory.openSession()) {
                for (Long id : seededFileIds) {
                    VectorStoreTestSupport.deleteByMdStorageId(vectorStore, id);
                    session.getMapper(AiCustomerServiceMdStorageMapper.class).deleteById(id);
                }
                session.commit();
            } finally {
                seededFileIds.clear();
                mdStorageId = null;
            }
        }
        if (!seededKbIds.isEmpty()) {
            try {
                // ⚠️ 先删文件再删知识库:文件表上的 kb_id 有外键指着知识库
                //    (ON DELETE SET NULL) —— 删知识库会把文件的归属置空,
                //    下次跑同一个用例就会拿到「没归属」的文件,断言就不准了
                for (Long id : seededKbIds) {
                    KnowledgeBaseTestSupport.delete(id);
                }
            } finally {
                seededKbIds.clear();
            }
        }
    }

    /**
     * 造一个知识库 —— 库里默认只有「默认知识库」那一行,
     * 要验「两个库互不串内容」就得再造一个出来。
     *
     * ⚠️ <b>文件表的 {@code kb_id} 有外键指着这张表</b>:不存在的知识库 ID 插不进去,
     * 所以这里必须真的插一行,不能拿个假的 ID 糊弄过去。
     *
     * @param code 知识库编码(每个用例用不一样的,免得撞车)
     * @param name 知识库名称
     * @return 新建的知识库 ID
     */
    private Long seedKnowledgeBase(String code, String name) {
        Long id = KnowledgeBaseTestSupport.create(code, name);
        seededKbIds.add(id);
        return id;
    }

    /**
     * 造一条文件 + 它的向量(模拟已完成的向量化)。
     *
     * @param content    块的内容
     * @param heading    块所属的小节(标题路径);null = 没有标题
     * @param similarity 相似度(和查询向量的相似度;距离 = 1 - 相似度)
     */
    private void seedVector(String content, String heading, double similarity) {
        seedVector(content, heading, similarity, null);
    }

    /**
     * 造一条文件 + 它的向量,并指定它属于哪个知识库。
     *
     * <p>⚠️ <b>文件表和向量元数据两边都要写归属</b> —— 这正是线上代码的做法:
     * 文件表是「准」,向量元数据是「快照」,检索时两边都要对得上。
     * 只写一边的话,测试会验出线上不存在的行为。
     *
     * @param content    块的内容
     * @param heading    块所属的小节(标题路径);null = 没有标题
     * @param similarity 相似度(和查询向量的相似度;距离 = 1 - 相似度)
     * @param kbId       所属知识库 ID;null = 不属于任何知识库
     */
    private void seedVector(String content, String heading, double similarity, Long kbId) {
        embedding.register(content, similarity);
        try (SqlSession session = factory.openSession()) {
            AiCustomerServiceMdStorageDO record = AiCustomerServiceMdStorageDO.builder()
                    .originalFileName("知识.md")
                    .newFileName("kb.md")
                    .filePath("kb.md")
                    .fileSize((long) content.length())
                    .fileHash("hash-" + java.util.UUID.randomUUID())
                    .status(AiCustomerServiceMdStorageMapper.STATUS_COMPLETED)
                    .kbId(kbId)
                    .deleted(false)
                    .build();
            session.getMapper(AiCustomerServiceMdStorageMapper.class).insert(record);
            session.commit();
            mdStorageId = record.getId();
            seededFileIds.add(mdStorageId);

            // ⚠️ 走真的向量库写入(内部会调桩 embedding 向量化 + upsert)
            Map<String, Object> metadata = new HashMap<>();
            metadata.put("mdStorageId", mdStorageId);
            metadata.put("chunkIndex", 0);
            metadata.put("heading", heading == null ? "" : heading);
            metadata.put("originalFileName", "知识.md");
            metadata.put("embeddingModel", "stub-model");
            // ⚠️ 归属也写进元数据:向量检索按它过滤(见 RagService#kbFilter)
            if (kbId != null) {
                metadata.put("kbId", kbId);
            }
            vectorStore.add(List.of(Document.builder()
                    .id(java.util.UUID.randomUUID().toString())
                    .text(content)
                    .metadata(metadata)
                    .build()));
        }
    }

    /** 造一个 RagService */
    private RagService ragService(SqlSession session, double maxDistance, double distanceMargin) {
        return ragService(session, maxDistance, distanceMargin, 2, true);
    }

    /** 造一个 RagService(把几个开关都摆出来) */
    private RagService ragService(SqlSession session, double maxDistance, double distanceMargin,
                                  int maxChunksPerSection, boolean keywordRecall) {
        return ragService(session, maxDistance, distanceMargin, maxChunksPerSection, keywordRecall, true);
    }

    /** 造一个 RagService(两路关键词召回的开关都摆出来) */
    private RagService ragService(SqlSession session, double maxDistance, double distanceMargin,
                                  int maxChunksPerSection, boolean keywordRecall, boolean esRecall) {
        return ragService(session, properties(maxDistance, distanceMargin, maxChunksPerSection,
                keywordRecall, esRecall));
    }

    /**
     * 造一份配置。
     *
     * @param maxDistance        余弦距离的绝对门槛
     * @param distanceMargin     余弦距离的相对门槛
     * @param maxChunksPerSection 同一个小节最多保留几条
     * @param keywordRecall      PG 字面召回开不开
     * @param esRecall           ES 全文召回开不开
     * @return 配置
     */
    private CustomerServiceProperties properties(double maxDistance, double distanceMargin,
                                                 int maxChunksPerSection, boolean keywordRecall,
                                                 boolean esRecall) {
        CustomerServiceProperties properties = new CustomerServiceProperties();
        properties.getVectorize().setTopK(5);
        properties.getVectorize().setMaxDistance(maxDistance);
        properties.getVectorize().setDistanceMargin(distanceMargin);
        properties.getVectorize().setMaxChunksPerSection(maxChunksPerSection);
        properties.getVectorize().setKeywordRecall(keywordRecall);
        properties.getElasticsearch().setRecallEnabled(esRecall);
        return properties;
    }

    /** 造一个 RagService(配置自己摆) */
    private RagService ragService(SqlSession session, CustomerServiceProperties properties) {
        return new RagService(vectorStore,
                session.getMapper(AiCustomerServiceMdStorageMapper.class),
                keywordChunkSearch,
                esChunkService,
                rerankService,
                properties);
    }

    /**
     * 造一个「ES 召回」的块 —— 同一个文件下的<b>另一块</b>(向量那边一条都没召回的那种)。
     *
     * @param fileId  文件 ID
     * @param content 正文
     * @return 文档块
     */
    private Document esChunk(Long fileId, String content) {
        Map<String, Object> metadata = new HashMap<>();
        metadata.put("mdStorageId", fileId);
        metadata.put("originalFileName", "知识.md");
        metadata.put("chunkIndex", 99);
        metadata.put("heading", "关于星球");
        return Document.builder()
                .id(java.util.UUID.randomUUID().toString())
                .text(content)
                .metadata(metadata)
                .build();
    }

    /**
     * 把问题登记成「查询的方向」—— 之后每个块的距离正好是「1 - 它登记的相似度」。
     *
     * @param question 查询文本
     * @return 原样返回(方便直接塞进 search())
     */
    private String query(String question) {
        embedding.asReference(question);
        return question;
    }

    @Test
    @DisplayName("检索 → 命中并且距离很小")
    void searchHits() {
        String content = "常见问题 > 退款政策是什么？\n购买后 7 天内可以无理由退款。";
        seedVector(content, "常见问题 > 退款政策", 1.0D);
        try (SqlSession session = factory.openSession()) {
            RagService ragService = ragService(session, 0.85D, 0.12D);

            List<RagHitVO> hits = ragService.search(content, null, 5);
            assertFalse(hits.isEmpty(), "同样的内容应该命中");
            assertTrue(hits.get(0).getDistance() < 0.01,
                    "同样的内容距离应该接近 0,实际 " + hits.get(0).getDistance());
            assertEquals(mdStorageId, hits.get(0).getMdStorageId(), "命中要带上所属文件");
            assertEquals("知识.md", hits.get(0).getOriginalFileName(), "命中要带上来源文件名");
        }
    }

    @Test
    @DisplayName("不相关的问题 → 全部被距离阈值挡掉(一条都不喂给模型)")
    void irrelevantHitsFilteredOut() {
        String content = "常见问题 > 退款政策是什么？\n购买后 7 天内可以无理由退款。";
        // 相似度 0.1 → 距离 0.9,离得很远
        seedVector(content, "常见问题 > 退款政策", 0.1D);
        try (SqlSession session = factory.openSession()) {
            RagService ragService = ragService(session, 0.85D, 0.12D);

            List<RagHitVO> hits = ragService.search(query("北京今天天气怎么样"), null, 5);
            assertTrue(hits.isEmpty(), "不相关的问题不该有命中,实际 " + hits.size() + " 条");
        }
    }

    @Test
    @DisplayName("阈值放宽 → 不相关的问题也能命中(证明是阈值挡的,不是检索本身)")
    void relaxedThresholdLetsItThrough() {
        String content = "常见问题 > 退款政策是什么？\n购买后 7 天内可以无理由退款。";
        seedVector(content, "常见问题 > 退款政策", 0.1D);
        try (SqlSession session = factory.openSession()) {
            RagService ragService = ragService(session, 2.0D, 0.12D);

            List<RagHitVO> hits = ragService.search(query("北京今天天气怎么样"), null, 5);
            assertFalse(hits.isEmpty(), "阈值放宽后应该能命中 —— 说明确实是阈值在挡");
        }
    }

    @Test
    @DisplayName("文件被删了 → 它的向量不再参与检索(向量库不知道文件状态,得回文件表核对)")
    void deletedFileVectorsAreIgnored() {
        String content = "常见问题 > 退款政策是什么？\n购买后 7 天内可以无理由退款。";
        seedVector(content, "常见问题 > 退款政策", 1.0D);
        try (SqlSession session = factory.openSession()) {
            // 先确认能命中
            assertFalse(ragService(session, 2.0D, 0.12D).search(content, null, 5).isEmpty(), "先确认能命中");

            // 把文件软删掉
            session.getMapper(AiCustomerServiceMdStorageMapper.class)
                    .delete(new LambdaQueryWrapper<AiCustomerServiceMdStorageDO>()
                            .eq(AiCustomerServiceMdStorageDO::getId, mdStorageId));
            session.commit();

            List<RagHitVO> hits = ragService(session, 2.0D, 0.12D).search(content, null, 5);
            // ⚠️ 断言的是「<b>这个文件</b>的向量不再出现」,不是「一条都不剩」:
            //    连的是开发库(和线上同一套数据),库里还躺着别的知识文件,
            //    它们的向量照样会被检索到 —— 那是正常的。
            assertTrue(hits.stream().noneMatch(hit -> mdStorageId.equals(hit.getMdStorageId())),
                    "文件都删了,它的向量不该再被检索出来,实际命中了 " + hits.size() + " 条");
        }
    }

    @Test
    @DisplayName("相对门槛 → 跟「最好的那条」差太远的命中被丢掉")
    void relativeMarginDropsFarHits() {
        seedVector("近的:退款政策是什么？", "常见问题 > 退款政策", 0.95D);   // 距离 0.05
        seedVector("中的:怎么加入星球？", "关于星球", 0.70D);                  // 距离 0.30
        seedVector("远的:星球的价格是多少？", "关于星球", 0.40D);              // 距离 0.60
        try (SqlSession session = factory.openSession()) {
            // 相对门槛 0.12:最好的一条是 0.05 → 超过 0.17 的一律丢掉
            RagService ragService = ragService(session, 0.9D, 0.12D);

            List<RagHitVO> hits = ragService.search(query("退款政策"), null, 5);
            assertEquals(1, hits.size(), "只有最近的那条该留下,实际 " + hits.size() + " 条");
            assertTrue(hits.get(0).getContent().contains("退款政策"));
        }
    }

    @Test
    @DisplayName("相对门槛关掉 → 绝对门槛之内的都留下")
    void relativeMarginCanBeDisabled() {
        seedVector("近的:退款政策是什么？", "常见问题 > 退款政策", 0.95D);   // 距离 0.05
        seedVector("中的:怎么加入星球？", "关于星球", 0.70D);                  // 距离 0.30
        seedVector("远的:星球的价格是多少？", "关于星球", 0.40D);              // 距离 0.60
        try (SqlSession session = factory.openSession()) {
            RagService ragService = ragService(session, 0.9D, 0.0D);

            List<RagHitVO> hits = ragService.search(query("退款政策"), null, 5);
            assertEquals(3, hits.size(), "绝对门槛(0.9)之内的三条都该留下,实际 " + hits.size() + " 条");
        }
    }

    @Test
    @DisplayName("同一个小节的几块 → 不能把名额占满,别的知识点才有位置")
    void sameSectionChunksDoNotFillAllSlots() {
        seedVector("退款政策第一片:7 天内可无理由退款。", "常见问题 > 退款政策", 0.95D);
        seedVector("退款政策第二片:退款怎么操作？", "常见问题 > 退款政策", 0.92D);
        seedVector("退款政策第三片:退款要多久到账？", "常见问题 > 退款政策", 0.90D);
        seedVector("加入方式:微信扫码即可加入。", "关于星球", 0.88D);
        try (SqlSession session = factory.openSession()) {
            // 只给 2 个名额:同一个小节最多占 1 个,另一个名额留给别的小节
            RagService ragService = ragService(session, 0.9D, 0.5D, 1, true);

            List<RagHitVO> hits = ragService.search(query("退款政策"), null, 2);
            assertEquals(2, hits.size(), "名额要填满,实际 " + hits.size() + " 条");
            assertTrue(hits.get(0).getContent().contains("退款政策"), "第一条是最相关的");
            assertTrue(hits.get(1).getContent().contains("加入方式"),
                    "第二个名额该给别的小节,实际 " + hits.get(1).getContent());
        }
    }

    @Test
    @DisplayName("多样性不够数 → 放开限制补齐(知识优先,不能少给模型)")
    void diversityIsRelaxedWhenNotEnoughHits() {
        seedVector("退款政策第一片:7 天内可无理由退款。", "常见问题 > 退款政策", 0.95D);
        seedVector("退款政策第二片:退款怎么操作？", "常见问题 > 退款政策", 0.92D);
        seedVector("退款政策第三片:退款要多久到账？", "常见问题 > 退款政策", 0.90D);
        try (SqlSession session = factory.openSession()) {
            // 只有一个小节,同节限 1 条 → 第一轮只能挑出 1 条,后面要放开限制补齐
            RagService ragService = ragService(session, 0.9D, 0.5D, 1, true);

            List<RagHitVO> hits = ragService.search(query("退款政策"), null, 3);
            assertEquals(3, hits.size(), "只有一个小节时也要把名额填满,实际 " + hits.size() + " 条");
        }
    }

    @Test
    @DisplayName("型号这类精确查询 → 语义召不回来时,靠关键词召回捞回来")
    void keywordRecallFindsExactCode() {
        // 这块和问题的语义几乎不搭(相似度 0.2 → 距离 0.8,被绝对门槛挡掉),
        // 但内容里白纸黑字写着 A3052 —— 靠字面匹配才能捞回来
        seedVector("A3052 支持蓝牙和 WiFi,标配 8GB 内存。", "产品规格", 0.2D);
        try (SqlSession session = factory.openSession()) {
            RagService ragService = ragService(session, 0.55D, 0.12D);

            List<RagHitVO> hits = ragService.search(query("A3052 支持蓝牙吗"), null, 5);
            assertFalse(hits.isEmpty(), "精确型号应该能被关键词召回捞回来");
            assertTrue(hits.get(0).getContent().contains("A3052"),
                    "命中的应该是写着 A3052 的那块,实际 " + hits.get(0).getContent());
        }
    }

    @Test
    @DisplayName("关掉关键词召回 → 精确查询退回纯向量(捞不回来)")
    void keywordRecallCanBeDisabled() {
        seedVector("A3052 支持蓝牙和 WiFi,标配 8GB 内存。", "产品规格", 0.2D);
        try (SqlSession session = factory.openSession()) {
            RagService ragService = ragService(session, 0.55D, 0.12D, 2, false);

            List<RagHitVO> hits = ragService.search(query("A3052 支持蓝牙吗"), null, 5);
            assertTrue(hits.isEmpty(), "关掉关键词召回就只剩向量那一路,实际 " + hits.size() + " 条");
        }
    }

    @Test
    @DisplayName("ES 那一路 → 向量「问不着」的字面长句,靠它捞回来")
    void esRecallFindsLiteralChunk() {
        // 这块的语义和问题几乎不搭(相似度 0.2 → 距离 0.8,被绝对门槛挡掉),
        // 但内容里字面就写着「加入星球」—— 向量召不回,字面能
        seedVector("A3052 支持蓝牙和 WiFi,标配 8GB 内存。", "产品规格", 0.2D);
        esChunkService.setSearchResult(List.of(esChunk(mdStorageId, "加入星球,你将获得专属的项目实战专栏。")));

        try (SqlSession session = factory.openSession()) {
            RagService ragService = ragService(session, 0.55D, 0.12D);

            List<RagHitVO> hits = ragService.search(query("加入星球都能享受哪些服务"), null, 5);
            assertFalse(hits.isEmpty(), "ES 那一路应该把那块捞回来");
            assertTrue(hits.get(0).getContent().contains("加入星球"),
                    "命中的应该是写着「加入星球」的那块,实际 " + hits.get(0).getContent());
            assertEquals(mdStorageId, hits.get(0).getMdStorageId(), "命中要带上所属文件");
        }
    }

    @Test
    @DisplayName("关掉 ES 召回 → 退回向量 + PG 字面两路")
    void esRecallCanBeDisabled() {
        seedVector("A3052 支持蓝牙和 WiFi,标配 8GB 内存。", "产品规格", 0.2D);
        esChunkService.setSearchResult(List.of(esChunk(mdStorageId, "加入星球,你将获得专属的项目实战专栏。")));

        try (SqlSession session = factory.openSession()) {
            RagService ragService = ragService(session, 0.55D, 0.12D, 2, true, false);

            List<RagHitVO> hits = ragService.search(query("加入星球都能享受哪些服务"), null, 5);
            assertTrue(hits.isEmpty(), "关掉 ES 召回就不该有这一路的命中,实际 " + hits.size() + " 条");
        }
    }

    @Test
    @DisplayName("ES 命中的文件被删了 → 那一路的命中也不算数(ES 自己不知道文件状态)")
    void deletedFileEsHitsAreIgnored() {
        seedVector("A3052 支持蓝牙和 WiFi,标配 8GB 内存。", "产品规格", 0.2D);
        esChunkService.setSearchResult(List.of(esChunk(mdStorageId, "加入星球,你将获得专属的项目实战专栏。")));

        try (SqlSession session = factory.openSession()) {
            // 先确认能命中
            assertFalse(ragService(session, 0.9D, 0.12D).search(query("加入星球"), null, 5).isEmpty(),
                    "先确认能命中");

            // 把文件软删掉
            session.getMapper(AiCustomerServiceMdStorageMapper.class)
                    .delete(new LambdaQueryWrapper<AiCustomerServiceMdStorageDO>()
                            .eq(AiCustomerServiceMdStorageDO::getId, mdStorageId));
            session.commit();

            List<RagHitVO> hits = ragService(session, 0.9D, 0.12D).search(query("加入星球"), null, 5);
            assertTrue(hits.stream().noneMatch(hit -> mdStorageId.equals(hit.getMdStorageId())),
                    "文件都删了,ES 那一路也不该再把它捞出来,实际命中了 " + hits.size() + " 条");
        }
    }

    @Test
    @DisplayName("ES 挂了 → 检索照常(降级成「没有关键词命中」)")
    void esFailureDegradesGracefully() {
        seedVector("常见问题 > 退款政策是什么？\n购买后 7 天内可以无理由退款。", "常见问题 > 退款政策", 1.0D);
        esChunkService.failSearch(true);

        try (SqlSession session = factory.openSession()) {
            RagService ragService = ragService(session, 0.9D, 0.12D);

            List<RagHitVO> hits = ragService.search(query("退款政策"), null, 5);
            assertFalse(hits.isEmpty(), "ES 挂了不该让整个检索失败,向量那一路照常");
        }
    }

    @Test
    @DisplayName("混合检索总开关关掉 → 关键词那两路整个不参与(ES 连查都不查)")
    void hybridSwitchTurnsOffKeywordRoutes() {
        // 这块的语义和问题几乎不搭(相似度 0.2 → 距离 0.8,被绝对门槛挡掉),
        // 只有 ES 那一路能把它捞回来 —— 混合检索关掉,它就该捞不回来了
        seedVector("A3052 支持蓝牙和 WiFi,标配 8GB 内存。", "产品规格", 0.2D);
        esChunkService.setSearchResult(List.of(esChunk(mdStorageId, "加入星球,你将获得专属的项目实战专栏。")));

        try (SqlSession session = factory.openSession()) {
            CustomerServiceProperties properties = properties(0.55D, 0.12D, 2, true, true);
            properties.getRetrieval().setHybridEnabled(false);

            List<RagHitVO> hits = ragService(session, properties).search(query("加入星球都能享受哪些服务"), null, 5);
            assertTrue(hits.isEmpty(), "混合检索关掉后,ES 那一路的命中不该算数,实际 " + hits.size() + " 条");
            assertEquals(0, esChunkService.searchCount(),
                    "混合检索关掉后,ES 那一路连查都不该查(省掉一次网络往返)");
        }
    }

    @Test
    @DisplayName("每路捞多深 → 按配置的值取(配置是底线,不够就按 top-k × 4)")
    void candidateDepthFollowsConfig() {
        seedVector("常见问题 > 退款政策是什么？\n购买后 7 天内可以无理由退款。", "常见问题 > 退款政策", 1.0D);

        try (SqlSession session = factory.openSession()) {
            // 默认:top-k = 5 → max(20, 5 × 4) = 20
            ragService(session, properties(0.9D, 0.12D, 2, true, true)).search(query("退款政策"), null, 5);
            assertEquals(20, esChunkService.lastSearchLimit(), "默认应该捞 20 条");

            // 调大底线 → 捞得更深(同一个块才有机会在两路里都出现,RRF 的加分才有意义)
            CustomerServiceProperties deeper = properties(0.9D, 0.12D, 2, true, true);
            deeper.getRetrieval().setEsTopK(35);
            ragService(session, deeper).search(query("退款政策"), null, 5);
            assertEquals(35, esChunkService.lastSearchLimit(), "调大之后应该捞 35 条");
        }
    }

    @Test
    @DisplayName("每路捞多深 → 至少得够填满 top-k(配置比 top-k × 4 还小时按倍数算)")
    void candidateDepthNeverGoesBelowWhatIsNeeded() {
        seedVector("常见问题 > 退款政策是什么？\n购买后 7 天内可以无理由退款。", "常见问题 > 退款政策", 1.0D);

        try (SqlSession session = factory.openSession()) {
            // 底线配成 2,但要 5 条 → 过滤完可能不够数,所以按 5 × 4 = 20 捞
            CustomerServiceProperties properties = properties(0.9D, 0.12D, 2, true, true);
            properties.getRetrieval().setEsTopK(2);

            ragService(session, properties).search(query("退款政策"), null, 5);
            assertEquals(20, esChunkService.lastSearchLimit(), "捞的条数不能少于 top-k × 4");
        }
    }

    @Test
    @DisplayName("重排开关关掉 → 检索链路一个字都不变(精排一次都不调)")
    void rerankDisabledKeepsOldBehavior() {
        seedVector("退款政策:7 天内可无理由退款。", "常见问题 > 退款政策", 0.95D);
        seedVector("加入方式:微信扫码即可加入。", "关于星球", 0.90D);

        try (SqlSession session = factory.openSession()) {
            List<RagHitVO> hits = ragService(session, properties(0.9D, 0.12D, 2, true, true))
                    .search(query("退款政策"), null, 5);

            assertEquals(0, rerankService.callCount(), "开关关掉时不该调精排");
            assertEquals(2, hits.size());
            assertTrue(hits.get(0).getContent().contains("退款政策"), "融合顺序里最近的那块在最前面");
        }
    }

    @Test
    @DisplayName("重排开着 → 顺序按重排结果走,条数按 top-n 截断")
    void rerankReordersAndTruncatesToTopN() {
        seedVector("退款政策:7 天内可无理由退款。", "常见问题 > 退款政策", 0.95D);
        seedVector("加入方式:微信扫码即可加入。", "关于星球", 0.90D);
        seedVector("价格:星球年费 89 元。", "关于星球", 0.88D);

        try (SqlSession session = factory.openSession()) {
            CustomerServiceProperties properties = properties(0.9D, 0.12D, 2, true, true);
            properties.getRerank().setEnabled(true);
            properties.getRerank().setTopN(2);
            properties.getRerank().setCandidateLimit(6);
            // 桩把候选倒过来 —— 精排之后的顺序就该是倒过来的
            rerankService.reverseOrder(true);

            List<RagHitVO> hits = ragService(session, properties).search(query("退款政策"), null, 5);

            assertEquals(1, rerankService.callCount(), "该调一次精排");
            assertEquals(3, rerankService.lastCandidates().size(), "候选池里应该有三块");
            assertEquals(2, hits.size(), "重排后按 top-n 截断(要 5 条也只给 2 条)");
            // 融合顺序是[退款,加入,价格],倒过来就是[价格,加入,退款] → 取前两条
            assertTrue(hits.get(0).getContent().contains("价格"), "第一条该是精排后最靠前的那块");
            assertTrue(hits.get(1).getContent().contains("加入方式"), "第二条该是精排后第二的那块");
        }
    }

    @Test
    @DisplayName("精排炸了 → 退回融合顺序,检索照常(不能被精排拖垮)")
    void rerankFailureFallsBackToFusionOrder() {
        seedVector("退款政策:7 天内可无理由退款。", "常见问题 > 退款政策", 0.95D);
        seedVector("加入方式:微信扫码即可加入。", "关于星球", 0.90D);

        try (SqlSession session = factory.openSession()) {
            CustomerServiceProperties properties = properties(0.9D, 0.12D, 2, true, true);
            properties.getRerank().setEnabled(true);
            properties.getRerank().setTopN(2);
            rerankService.fail(true);

            List<RagHitVO> hits = ragService(session, properties).search(query("退款政策"), null, 5);

            assertFalse(hits.isEmpty(), "精排炸了也要能检索到东西");
            assertTrue(hits.get(0).getContent().contains("退款政策"), "退回融合顺序 → 最近的那块还在最前面");
        }
    }

    @Test
    @DisplayName("多知识库隔离 → 别的知识库的内容一条都不进上下文")
    void knowledgeBaseIsolationKeepsOtherKbOut() {
        Long kbPlanet = seedKnowledgeBase("test-kb-planet", "星球客服库");
        Long kbShop = seedKnowledgeBase("test-kb-shop", "商城客服库");
        // 两边问的是同一件事(退款政策)—— 隔离要是没做,两条会一起进上下文
        seedVector("星球退款政策:3 天无理由退款。", "星球 > 退款政策", 0.95D, kbPlanet);
        seedVector("商城退款政策:7 天无理由退款。", "商城 > 退款政策", 0.99D, kbShop);

        try (SqlSession session = factory.openSession()) {
            List<RagHitVO> hits = ragService(session, 0.9D, 0.12D).search(query("退款政策"), kbPlanet, 5);

            assertFalse(hits.isEmpty(), "本知识库的内容应该查得到");
            assertTrue(hits.stream().allMatch(hit -> hit.getContent().contains("星球")),
                    "商城那条不该进上下文,实际命中:" + hits.stream().map(RagHitVO::getContent).toList());
        }
    }

    @Test
    @DisplayName("知识库过滤得进 SQL → 别的库把候选池占满了,本库的内容也捞得回来")
    void knowledgeBaseFilterMustReachTheSql() {
        Long kbPlanet = seedKnowledgeBase("test-kb-planet-2", "星球客服库");
        Long kbShop = seedKnowledgeBase("test-kb-shop-2", "商城客服库");
        // 本库这一条离得远一点(距离 0.20)
        seedVector("星球退款政策:3 天无理由退款。", "星球 > 退款政策", 0.80D, kbPlanet);
        // 别的库塞 8 条更近的(距离 0.05)—— 足以把候选池占满
        for (int i = 0; i < 8; i++) {
            seedVector("商城退款政策第 " + i + " 条:7 天无理由退款。", "商城 > 退款政策", 0.95D, kbShop);
        }

        try (SqlSession session = factory.openSession()) {
            // top-k = 1 → 候选池 = max(vector-top-k, 1 × 4) = 4 条
            CustomerServiceProperties properties = properties(0.9D, 0.5D, 2, true, true);
            properties.getRetrieval().setVectorTopK(2);

            List<RagHitVO> hits = ragService(session, properties).search(query("退款政策"), kbPlanet, 1);

            // ⚠️ 这是本用例的命门:知识库过滤要是「捞回来再筛」,
            //    候选池(4 条)会被商城那 8 条更近的占满 → 筛完一条不剩,
            //    表现就是「明明有这条知识,却说查不到」。
            //    过滤进了 SQL,候选池里就只有本库那一条。
            assertFalse(hits.isEmpty(), "过滤没进 SQL 的话,本库这条被别的库挤出了候选池");
            assertTrue(hits.get(0).getContent().contains("星球"));
        }
    }

    @Test
    @DisplayName("不指定知识库 → 不过滤,两个库的内容都能查到")
    void noKnowledgeBaseMeansNoFilter() {
        Long kbPlanet = seedKnowledgeBase("test-kb-planet-3", "星球客服库");
        Long kbShop = seedKnowledgeBase("test-kb-shop-3", "商城客服库");
        seedVector("星球退款政策:3 天无理由退款。", "星球 > 退款政策", 0.95D, kbPlanet);
        seedVector("商城退款政策:7 天无理由退款。", "商城 > 退款政策", 0.93D, kbShop);

        try (SqlSession session = factory.openSession()) {
            List<RagHitVO> hits = ragService(session, 0.9D, 0.12D).search(query("退款政策"), null, 5);

            assertEquals(2, hits.size(), "不按知识库过滤时,两个库的内容都该查得到,实际 " + hits.size() + " 条");
        }
    }
}
