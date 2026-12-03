package com.quanxiaoha.xiaohaairobot.support;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.ai.document.Document;
import org.springframework.ai.document.DocumentMetadata;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * {@link RrfFusion} 的单元测试 —— RRF 融合算法本身的验算。
 *
 * <p>⚠️ <b>为什么这个测试不碰数据库也不碰 ES</b>:融合算法是纯计算 ——
 * 喂给它几组「名次」,它就该算出对应的融合分和顺序。
 * 掺上数据库和 ES 之后,一旦结果不对,你分不清是算法错了还是数据变了 ——
 * 那种测试基本等于没有。所以这里<b>只验算术</b>。
 *
 * <p>📌 <b>算术的来源</b>:公式 {@code score(d) = Σ 1/(k + rank_i(d))},k 取 60(业界默认值)。
 * 第 1 名贡献 1/61 ≈ 0.016393,第 2 名 1/62 ≈ 0.016129,
 * 第 8 名 1/68 ≈ 0.014706 —— 同一个块在两路里都出现时,两份贡献相加。
 */
class RrfFusionTests {

    /** RRF 的常数(和配置里的默认值一致) */
    private static final int K = 60;

    /**
     * 造一个块。
     *
     * @param id       块 ID
     * @param distance 距离(越小越像);null = 没有距离元数据
     * @return 文档块
     */
    private static Document chunk(String id, Double distance) {
        Map<String, Object> metadata = new LinkedHashMap<>();
        metadata.put("mdStorageId", 1L);
        if (distance != null) {
            metadata.put(DocumentMetadata.DISTANCE.value(), distance);
        }
        return Document.builder()
                .id(id)
                .text("内容-" + id)
                .metadata(metadata)
                .build();
    }

    /**
     * 造几块(依次是第 1、2、3…名)。
     *
     * @param ids 块 ID(按名次从前往后)
     * @return 文档块列表
     */
    private static List<Document> route(String... ids) {
        List<Document> documents = new ArrayList<>();
        for (String id : ids) {
            documents.add(chunk(id, null));
        }
        return documents;
    }

    /**
     * 造几路召回结果。
     *
     * @return 路名 → 命中列表(按名次从前往后)
     */
    @SuppressWarnings("unchecked")
    private static Map<String, List<Document>> routes(Object... pairs) {
        Map<String, List<Document>> routes = new LinkedHashMap<>();
        for (int i = 0; i < pairs.length; i += 2) {
            routes.put((String) pairs[i], (List<Document>) pairs[i + 1]);
        }
        return routes;
    }

    @Test
    @DisplayName("只有一路 → 顺序不变,得分按名次递减")
    void singleRouteKeepsOrder() {
        RrfFusion.Result result = RrfFusion.fuse(routes("V", route("a", "b", "c")), K);

        assertEquals(List.of("a", "b", "c"),
                result.documents().stream().map(Document::getId).toList());
        // 第 1 名 1/61,第 2 名 1/62,第 3 名 1/63
        assertEquals(1.0D / 61, result.scoreOf("a"), 1e-12);
        assertEquals(1.0D / 62, result.scoreOf("b"), 1e-12);
        assertEquals(1.0D / 63, result.scoreOf("c"), 1e-12);
    }

    @Test
    @DisplayName("两路都命中的块 → 两份贡献相加,自然排到前面")
    void twoRoutesSumContributions() {
        // 向量路:服务清单排第 8(前面 7 块是别的东西);关键词路:服务清单排第 1
        RrfFusion.Result result = RrfFusion.fuse(routes(
                "V", route("v1", "v2", "v3", "v4", "v5", "v6", "v7", "services"),
                "E", route("services", "refund")), K);

        // 服务清单:1/68(向量第 8 名)+ 1/61(关键词第 1 名)
        assertEquals(1.0D / 68 + 1.0D / 61, result.scoreOf("services"), 1e-12);
        // 只被向量认的第 1 名:1/61 —— 比分两路都命中的那块低
        assertEquals(1.0D / 61, result.scoreOf("v1"), 1e-12);
        // 两路都命中的块排第一
        assertEquals("services", result.documents().get(0).getId());
        assertEquals("V8+E1", result.sourceOf("services"));
    }

    @Test
    @DisplayName("同一个块在两路里都出现 → 只出现一次(去重)")
    void sameChunkIsDeduped() {
        RrfFusion.Result result = RrfFusion.fuse(routes(
                "V", route("a", "b"),
                "E", route("a", "b")), K);

        assertEquals(2, result.documents().size(), "两个块,不该被拆成四个");
        assertEquals(List.of("a", "b"),
                result.documents().stream().map(Document::getId).toList());
    }

    @Test
    @DisplayName("名次从 1 开始 —— 第 1 名是 1/(k+1),不是 1/k")
    void rankStartsAtOne() {
        RrfFusion.Result result = RrfFusion.fuse(routes("V", route("a")), K);

        assertEquals(1.0D / (K + 1), result.scoreOf("a"), 1e-12);
    }

    @Test
    @DisplayName("k 可配置 —— 调大 → 名次之间的差距被抹平")
    void kIsConfigurable() {
        RrfFusion.Result big = RrfFusion.fuse(routes("V", route("a", "b")), 600);
        // k=600:第 1 名 1/601,第 2 名 1/602 —— 差距比 k=60 时小得多
        assertEquals(1.0D / 601, big.scoreOf("a"), 1e-12);
        assertTrue(big.scoreOf("a") - big.scoreOf("b") < 0.00001D,
                "k 调大后第 1、2 名的差距应该很小,实际 "
                        + (big.scoreOf("a") - big.scoreOf("b")));
    }

    @Test
    @DisplayName("同分 → 距离小的排前面(向量认的块比只有 ES 认的块靠前)")
    void tieBreaksByDistance() {
        // 优惠券:向量第 1 名(有距离 0.12);服务清单:只有关键词第 1 名(没距离)
        // 两者得分都是 1/61 —— 同分
        Map<String, List<Document>> routes = new LinkedHashMap<>();
        routes.put("V", List.of(chunk("coupon", 0.12D)));
        routes.put("E", List.of(chunk("services", null)));

        RrfFusion.Result result = RrfFusion.fuse(routes, K);

        assertEquals(1.0D / 61, result.scoreOf("coupon"), 1e-12);
        assertEquals(1.0D / 61, result.scoreOf("services"), 1e-12);
        assertEquals("coupon", result.documents().get(0).getId(),
                "同分时,带距离(向量认的)那个排前面");
    }

    @Test
    @DisplayName("同分又都没有距离 → 按块 ID 排(结果可复现,不靠遍历顺序)")
    void tieBreaksDeterministicallyById() {
        // 两个块各自在<b>不同的路</b>里都是第 1 名 → 得分一样(1/61),又都没有距离
        // → 必须有一个稳定的、不依赖遍历顺序的顺序
        RrfFusion.Result first = RrfFusion.fuse(routes(
                "V", route("zzz"),
                "E", route("aaa")), K);
        RrfFusion.Result second = RrfFusion.fuse(routes(
                "V", route("aaa"),
                "E", route("zzz")), K);

        assertEquals(1.0D / 61, first.scoreOf("aaa"), 1e-12);
        assertEquals(1.0D / 61, first.scoreOf("zzz"), 1e-12);
        assertEquals(List.of("aaa", "zzz"),
                first.documents().stream().map(Document::getId).toList());
        assertEquals(List.of("aaa", "zzz"),
                second.documents().stream().map(Document::getId).toList(),
                "同样的两个块,换个输入顺序,输出顺序也得一样");
    }

    @Test
    @DisplayName("同一个块多路命中 → 各路的元数据都留着(向量给 distance、ES 给 esScore)")
    void metadataIsMergedAcrossRoutes() {
        Map<String, List<Document>> routes = new LinkedHashMap<>();
        routes.put("V", List.of(chunk("a", 0.12D)));
        Map<String, Object> esMetadata = new LinkedHashMap<>();
        esMetadata.put("mdStorageId", 1L);
        esMetadata.put("esScore", 3.47D);
        routes.put("E", List.of(Document.builder()
                .id("a")
                .text("内容-a")
                .metadata(esMetadata)
                .build()));

        RrfFusion.Result result = RrfFusion.fuse(routes, K);
        Document merged = result.documents().get(0);

        assertEquals(0.12D, merged.getMetadata().get(DocumentMetadata.DISTANCE.value()));
        assertEquals(3.47D, merged.getMetadata().get("esScore"),
                "ES 那一路的分数也得留着 —— 排查「这条为什么被捞上来」时两个分数都要看");
    }

    @Test
    @DisplayName("合并元数据不许就地改召回那一路返回的块")
    void mergingDoesNotMutateTheSourceDocument() {
        Document vectorChunk = chunk("a", 0.12D);
        Map<String, Object> esMetadata = new LinkedHashMap<>();
        esMetadata.put("esScore", 3.47D);
        Map<String, List<Document>> routes = new LinkedHashMap<>();
        routes.put("V", List.of(vectorChunk));
        routes.put("E", List.of(Document.builder().id("a").text("内容-a").metadata(esMetadata).build()));

        RrfFusion.Result result = RrfFusion.fuse(routes, K);

        assertNotSame(vectorChunk, result.documents().get(0), "应该复制一份再改,不能就地改");
        assertTrue(vectorChunk.getMetadata().get("esScore") == null,
                "原来那个块的元数据不能被就地污染");
    }

    @Test
    @DisplayName("空的召回结果 → 空的融合结果(不抛异常)")
    void emptyRoutesProduceEmptyResult() {
        assertTrue(RrfFusion.fuse(routes(), K).documents().isEmpty());
        assertTrue(RrfFusion.fuse(routes("V", List.of()), K).documents().isEmpty());
        assertTrue(RrfFusion.fuse(null, K).documents().isEmpty());
    }

    @Test
    @DisplayName("k 配成负数 → 夹到 0,不能算出无穷大")
    void negativeKIsClamped() {
        RrfFusion.Result result = RrfFusion.fuse(routes("V", route("a")), -1);

        // k=0:第 1 名 1/(0+1) = 1
        assertEquals(1.0D, result.scoreOf("a"), 1e-12);
        assertTrue(Double.isFinite(result.scoreOf("a")), "得分不能是无穷大");
    }
}
