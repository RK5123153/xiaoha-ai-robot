package com.quanxiaoha.xiaohaairobot.support;

import com.quanxiaoha.xiaohaairobot.MybatisTestSupport;
import org.springframework.ai.vectorstore.pgvector.PgVectorStore;
import org.springframework.jdbc.core.JdbcTemplate;

import java.sql.SQLException;
import java.util.List;

/**
 * 测试用的向量库 —— 连的是真 PostgreSQL,但**用的是测试专用的表**。
 *
 * <p>用的是 Spring AI 的 {@link PgVectorStore}(和生产同一套实现),
 * 所以「写进去 → 检索出来」这条链路在测试里也是真的,不是拿内存版糊弄。
 *
 * <p>⚠️ <b>为什么不能直接用生产表 {@code t_vector_store}</b> —— 两个坏处,都是实测撞过的:
 * <ol>
 *   <li><b>会污染用户的知识库</b>:测试往生产表里写向量,清的时候只删得掉自己那几条;
 *       数量对不上就留下垃圾向量(检索时还会被这些垃圾挤掉位置)。</li>
 *   <li><b>测试会随机挂</b>:生产表上建了 <b>HNSW 近似索引</b>
 *       (见 {@code application.yml} 的 {@code index-type: HNSW}),而测试塞进去的向量是
 *       <b>桩 embedding</b> 算的 —— 和表里其它(真模型算的)向量<b>不在同一个分布里</b>。
 *       表里的向量一多,近似检索就可能<b>压根找不着</b>那个桩向量 → 检索断言随机失败;
 *       反过来,别的知识块的向量也可能混进「不相关的问题应该一条都不命中」那个用例。</li>
 * </ol>
 * 换成测试专用表:表结构一样(PgVectorStore 自己按同一套 DDL 建),里面<b>只有测试自己的向量</b>
 * → 断言稳定,也不碰用户的库。
 *
 * <p>⚠️ <b>测试表不建 HNSW 索引</b>:表里就那么一两条向量,近似检索没有意义,
 * 精确算距离反而更稳(索引一建,「找不找得到」就成了近似算法的运气问题)。
 */
public final class VectorStoreTestSupport {

    /** 生产用的向量表名(和应用配置一致) */
    public static final String TABLE_NAME = "t_vector_store";

    /** 测试专用的向量表名 —— 结构一样,但不共用数据 */
    public static final String TEST_TABLE_NAME = "t_vector_store_test";

    private VectorStoreTestSupport() {
    }

    /**
     * 造一个连着真库的向量库 —— 但落在<b>测试专用表</b>上。
     *
     * <p>⚠️ <b>别在这里删表</b>:一个测试类里可能要造好几个向量库实例
     * (比如「先往向量库里塞点东西再删」的用例,得自己拿着实例),
     * 删表会把前一个实例写进去的数据一起抹掉。
     * 删表交给 {@link #dropTestTable()},由测试类在 {@code @BeforeAll} / {@code @AfterAll} 里调。
     *
     * @param embeddingClient 向量化客户端(测试里用桩)
     * @return 向量库
     */
    public static PgVectorStore vectorStore(EmbeddingClient embeddingClient) {
        JdbcTemplate jdbcTemplate = new JdbcTemplate(MybatisTestSupport.dataSource());
        PgVectorStore vectorStore = PgVectorStore.builder(jdbcTemplate, embeddingClient)
                .schemaName("public")
                .vectorTableName(TEST_TABLE_NAME)
                .idType(PgVectorStore.PgIdType.UUID)
                .distanceType(PgVectorStore.PgDistanceType.COSINE_DISTANCE)
                .dimensions(embeddingClient.dimensions())
                // ⚠️ **不建近似索引**:生产表上有 HNSW(见 application.yml 的 index-type),
                //    框架的默认值也是 HNSW。测试里要的是**确定的**距离 ——
                //    近似检索是「大概找最近的」,表里的向量一多就可能找不着某个,
                //    断言就成了运气问题。测试表里就那么一两条向量,精确算距离既准又快。
                .indexType(PgVectorStore.PgIndexType.NONE)
                // 表结构交给框架建(幂等:CREATE ... IF NOT EXISTS)
                .initializeSchema(true)
                .build();
        // ⚠️ 建表是在 afterPropertiesSet() 里做的 —— 那是 Spring 的初始化回调,
        //    手工 new 出来的对象没人调它,得自己调一次(应用里由 Spring 调 ✓)
        vectorStore.afterPropertiesSet();
        return vectorStore;
    }

    /**
     * 把测试专用表整个删掉 —— <b>每个测试类开始前和结束后各调一次</b>。
     *
     * <p>开始前删:保证表里是空的(上一次跑剩下来的、或者维度不对的老表,一律清掉重建)。
     * 结束后删:不在用户的库里留任何东西。
     *
     * <p>⚠️ <b>删的是测试表,不是生产表</b> —— 生产表 {@code t_vector_store} 里
     * 是用户真正的知识库向量,谁都不许碰。
     */
    public static void dropTestTable() {
        try {
            JdbcTemplate jdbcTemplate = new JdbcTemplate(MybatisTestSupport.dataSource());
            jdbcTemplate.execute("DROP TABLE IF EXISTS public." + TEST_TABLE_NAME + " CASCADE");
        } catch (RuntimeException e) {
            // 删不掉不该把测试搞挂 —— 顶多下一轮跑的时候表里有点残留
            System.err.println("[vector-test] 删测试向量表失败: " + e.getMessage());
        }
    }

    /**
     * 清掉某个文件的向量 —— 测试之间互相不干扰。
     *
     * @param vectorStore 向量库
     * @param mdStorageId 文件 ID
     */
    public static void deleteByMdStorageId(PgVectorStore vectorStore, long mdStorageId) {
        vectorStore.delete("mdStorageId == " + mdStorageId);
    }

    /**
     * 数一数某个文件下面有几条向量。
     *
     * @param mdStorageId 文件 ID
     * @return 向量条数
     */
    public static long countVectors(long mdStorageId) {
        JdbcTemplate jdbcTemplate = new JdbcTemplate(MybatisTestSupport.dataSource());
        Long count = jdbcTemplate.queryForObject(
                "SELECT count(*) FROM public." + TEST_TABLE_NAME + " WHERE metadata->>'mdStorageId' = ?",
                Long.class, String.valueOf(mdStorageId));
        return (count == null) ? 0L : count;
    }

    /**
     * 列出某个文件下面的向量 ID —— 用来验「向量表里的块」和「ES 里的块」是同一批。
     *
     * @param mdStorageId 文件 ID
     * @return 向量 ID(已排序)
     */
    public static List<String> vectorIds(long mdStorageId) {
        JdbcTemplate jdbcTemplate = new JdbcTemplate(MybatisTestSupport.dataSource());
        return jdbcTemplate.queryForList(
                "SELECT id::text FROM public." + TEST_TABLE_NAME + " WHERE metadata->>'mdStorageId' = ? ORDER BY 1",
                String.class, String.valueOf(mdStorageId));
    }
}
