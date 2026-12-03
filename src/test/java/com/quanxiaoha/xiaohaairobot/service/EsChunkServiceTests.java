package com.quanxiaoha.xiaohaairobot.service;

import co.elastic.clients.elasticsearch.ElasticsearchClient;
import co.elastic.clients.elasticsearch._types.mapping.TypeMapping;
import com.quanxiaoha.xiaohaairobot.config.CustomerServiceProperties;
import com.quanxiaoha.xiaohaairobot.support.EsTestSupport;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.ai.document.Document;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * {@link EsChunkServiceImpl} 的集成测试 —— 连的是<b>真的 ES</b>(和 PG 那套一样的做法)。
 *
 * <p>重点验四件事:
 * <ul>
 *   <li><b>索引映射建对了</b>:正文用 IK 分词,归属信息是 keyword(不然按文件清理会失效);</li>
 *   <li><b>{@code _id} 就是块 ID</b> —— 和 PGVector 里的那个一致,融合时才能按 ID 对上;</li>
 *   <li><b>中文能搜到</b>(这正是加 ES 这一路的意义:向量「问不着」的字面长句);</li>
 *   <li><b>删文件时能把 ES 里的块清干净</b>(不然删掉的知识照样会被检索到)。</li>
 * </ul>
 *
 * <p>⚠️ <b>用的是独立的测试索引</b>(见 {@link EsTestSupport#TEST_INDEX}),
 * 收尾会删掉 —— 不碰开发那个索引(自测时要手工查它)。
 *
 * <p>⚠️ ES 连不上就<b>跳过</b>这些用例,不让整个构建挂掉。
 */
class EsChunkServiceTests {

    /** ES 客户端(真的) */
    private static ElasticsearchClient client;

    /** 被测的服务 */
    private static EsChunkServiceImpl service;

    /** 本次造出来的文件 ID(收尾时要清掉) */
    private final Map<Long, String> seededFiles = new HashMap<>();

    @BeforeAll
    static void setUpClass() {
        client = EsTestSupport.client();
        // ⚠️ ES 连不上就跳过整个类 —— 别让构建挂在这台机器没有 ES 的环境上
        assumeTrue(EsTestSupport.reachable(client), "连不上 ES,跳过 ES 相关测试");

        CustomerServiceProperties properties = new CustomerServiceProperties();
        properties.getElasticsearch().setIndexName(EsTestSupport.TEST_INDEX);
        service = new EsChunkServiceImpl(client, properties);
    }

    @AfterAll
    static void tearDownClass() {
        if (client != null) {
            EsTestSupport.dropTestIndex(client);
        }
    }

    @BeforeEach
    void setUp() {
        // ⚠️ 每个用例都从「干净的索引」开始:上一个用例留下的数据会干扰断言
        EsTestSupport.dropTestIndex(client);
    }

    @AfterEach
    void cleanUp() {
        for (Long fileId : seededFiles.keySet()) {
            try {
                service.deleteByFileId(fileId);
            } catch (Exception e) {
                // 收尾清理失败不用管(索引整个会被删掉)
            }
        }
        seededFiles.clear();
    }

    /**
     * 造一个「属于某个文件的块」。
     *
     * @param fileId   文件 ID
     * @param chunkIndex 块序号
     * @param content  正文
     * @param kbId     知识库 ID;null = 不属于任何知识库
     * @return 文档块
     */
    private Document chunk(Long fileId, int chunkIndex, String content, Long kbId) {
        Map<String, Object> metadata = new HashMap<>();
        metadata.put("mdStorageId", fileId);
        metadata.put("originalFileName", "小哈星球客服FAQ.md");
        metadata.put("chunkIndex", chunkIndex);
        metadata.put("heading", "常见问题 > 服务清单");
        if (kbId != null) {
            metadata.put("kbId", kbId);
        }
        seededFiles.put(fileId, "小哈星球客服FAQ.md");
        return Document.builder()
                .id(UUID.nameUUIDFromBytes(("md:" + fileId + ":" + chunkIndex).getBytes()).toString())
                .text(content)
                .metadata(metadata)
                .build();
    }

    @Test
    @DisplayName("建索引 → 映射按预期来(正文 IK 分词,归属信息 keyword)")
    void ensureIndexCreatesExpectedMapping() throws Exception {
        service.ensureIndex();

        TypeMapping mapping = client.indices().get(g -> g.index(EsTestSupport.TEST_INDEX))
                .get(EsTestSupport.TEST_INDEX).mappings();
        assertNotNull(mapping, "索引应该建出来了");

        // 正文:text + 建索引 ik_max_word / 查询 ik_smart
        var content = mapping.properties().get("content");
        assertNotNull(content, "content 字段应该在映射里");
        assertEquals("ik_max_word", content.text().analyzer(), "建索引应该用 ik_max_word");
        assertEquals("ik_smart", content.text().searchAnalyzer(), "查询应该用 ik_smart");

        // 归属信息:keyword(不分词,不然按 file_id 精确匹配会失效)
        assertNotNull(mapping.properties().get("file_id").keyword(), "file_id 应该是 keyword");
        assertNotNull(mapping.properties().get("kb_id").keyword(), "kb_id 应该是 keyword");
        assertNotNull(mapping.properties().get("original_file_name").keyword(), "original_file_name 应该是 keyword");
    }

    @Test
    @DisplayName("写文档块 → _id 就是块 ID(和 PGVector 里的那个一致)")
    void saveChunksKeepsDocumentId() throws Exception {
        Document chunk = chunk(9001L, 0, "星球是博主「犬小哈」运营的 Java 项目实战社群。", null);

        service.saveChunks(List.of(chunk));

        var hits = client.search(s -> s.index(EsTestSupport.TEST_INDEX).size(10), Map.class).hits().hits();
        assertEquals(1, hits.size(), "应该只写进去一条");
        assertEquals(chunk.getId(), hits.get(0).id(), "_id 必须复用块 ID —— 两边靠它对上");
        Map<String, Object> source = hits.get(0).source();
        assertEquals("9001", String.valueOf(source.get("file_id")), "file_id 要能对上");
        assertEquals("小哈星球客服FAQ.md", source.get("original_file_name"), "文件名要能对上");
    }

    @Test
    @DisplayName("写文档块 → 同一个 ID 重复写是覆盖,不是插两份")
    void saveChunksIsIdempotent() throws Exception {
        Document chunk = chunk(9002L, 0, "加入星球,你将获得专属的项目实战专栏。", null);

        service.saveChunks(List.of(chunk));
        service.saveChunks(List.of(chunk));

        long count = client.count(c -> c.index(EsTestSupport.TEST_INDEX)).count();
        assertEquals(1, count, "同一个块重复写不该多出来一条");
    }

    @Test
    @DisplayName("中文检索 → 能搜到(这正是加 ES 这一路的意义)")
    void searchFindsChineseChunk() throws Exception {
        service.saveChunks(List.of(
                chunk(9003L, 0, "星球是博主「犬小哈」运营的 Java 项目实战社群,主打陪伴式项目实战教学。", null),
                chunk(9003L, 1, "可以,星球支持 3 天无理由全额退款。", null)));

        List<Document> hits = service.search("加入星球都能享受哪些服务", null, 5);

        assertFalse(hits.isEmpty(), "中文长句应该能搜到东西");
        assertTrue(hits.get(0).getText().contains("星球"), "第一条应该是提到星球的块,实际 " + hits.get(0).getText());
        // ⚠️ 命中要带上归属信息 —— 前端要靠它告诉用户「这句是知识库里哪一条说的」
        assertEquals(9003L, hits.get(0).getMetadata().get("mdStorageId"), "命中要带上所属文件");
    }

    @Test
    @DisplayName("按知识库过滤 → 别的知识库的块不该被搜出来")
    void searchFiltersByKnowledgeBase() throws Exception {
        service.saveChunks(List.of(
                chunk(9004L, 0, "退款政策:购买后 7 天内可以无理由退款。", 77L),
                chunk(9005L, 0, "退款政策:购买后 15 天内可以无理由退款。", 88L)));

        List<Document> mine = service.search("退款政策", 77L, 5);
        assertEquals(1, mine.size(), "只该搜到本知识库的那一条,实际 " + mine.size() + " 条");
        assertEquals(9004L, mine.get(0).getMetadata().get("mdStorageId"), "命中的应该是本知识库的文件");

        // ⚠️ 不属于任何知识库的文件(kb_id 是空),对**任何**知识库都不可见 ——
        //    它不属于这个业务,就不该被这个业务的答案带出来。
        //    (文件必须恰好属于一个知识库:没指定时落到默认知识库,
        //     见 KnowledgeBaseService#resolveKbId。)
        service.saveChunks(List.of(chunk(9006L, 0, "退款政策:通用条款。", null)));
        List<Document> withGlobal = service.search("退款政策", 77L, 5);
        assertEquals(1, withGlobal.size(),
                "没归到任何知识库的文件对任何知识库都不可见,实际 " + withGlobal.size() + " 条");
    }

    @Test
    @DisplayName("相对门槛 → 蹭上来的弱命中被挡掉(分数不到最好那条的 30%)")
    void weakHitsAreDropped() throws Exception {
        service.saveChunks(List.of(
                chunk(9009L, 0, "星球简介：加入星球，你将获得专属的项目实战专栏、一对一提问答疑、简历优化指导。", null),
                chunk(9009L, 1, "退款政策：购买后 7 天内可以无理由退款，款项原路返回。", null)));

        List<Document> hits = service.search("加入星球都能享受哪些服务", null, 5);

        assertFalse(hits.isEmpty(), "相关的那块要留下");
        // ⚠️ 「退款政策」那块是靠「服务」两个字蹭上的,分数只有最高那条的几十分之一 ——
        //    它进了提示词,模型可能拿它当依据编答案(而它和问题其实没关系)。
        assertTrue(hits.stream().noneMatch(hit -> hit.getText().contains("退款政策")),
                "蹭上来的弱命中应该被相对门槛挡掉,实际留下 " + hits.size() + " 条");
    }

    @Test
    @DisplayName("按文件删除 → 这个文件的块全没了,别的文件的还在")
    void deleteByFileIdRemovesOnlyThatFile() throws Exception {
        service.saveChunks(List.of(
                chunk(9007L, 0, "退款政策:7 天无理由退款。", null),
                chunk(9007L, 1, "退款政策:退款原路返回。", null),
                chunk(9008L, 0, "加入星球:微信扫码即可加入。", null)));

        service.deleteByFileId(9007L);

        assertEquals(1, client.count(c -> c.index(EsTestSupport.TEST_INDEX)).count(),
                "被删文件的块应该清干净了,别的文件的要留着");
    }

    @Test
    @DisplayName("索引都还没有 → 删文件和检索都不该炸")
    void missingIndexIsNoProblem() throws Exception {
        // 索引不存在时:删除是「没什么可删」,检索是「没命中」
        service.deleteByFileId(9999L);
        assertTrue(service.search("随便什么", null, 5).isEmpty(), "索引不存在就该返回空,而不是抛异常");
    }
}
