package com.quanxiaoha.xiaohaairobot.support;

import com.quanxiaoha.xiaohaairobot.MybatisTestSupport;
import org.springframework.ai.vectorstore.pgvector.PgVectorStore;
import org.springframework.jdbc.core.JdbcTemplate;

/**
 * 测试用的向量库 —— 连的是真 PostgreSQL(和开发环境同一个库),embedding 用桩。
 *
 * <p>⚠️ 用的是 Spring AI 的 {@link PgVectorStore}(和生产同一套实现),
 * 所以「写进去 → 检索出来」这条链路在测试里也是真的,不是拿内存版糊弄。
 */
public final class VectorStoreTestSupport {

    /** 向量表名(和应用配置一致) */
    public static final String TABLE_NAME = "t_vector_store";

    private VectorStoreTestSupport() {
    }

    /**
     * 造一个连着真库的向量库。
     *
     * @param embeddingClient 向量化客户端(测试里用桩)
     * @return 向量库
     */
    public static PgVectorStore vectorStore(EmbeddingClient embeddingClient) {
        JdbcTemplate jdbcTemplate = new JdbcTemplate(MybatisTestSupport.dataSource());
        PgVectorStore vectorStore = PgVectorStore.builder(jdbcTemplate, embeddingClient)
                .schemaName("public")
                .vectorTableName(TABLE_NAME)
                .idType(PgVectorStore.PgIdType.UUID)
                .distanceType(PgVectorStore.PgDistanceType.COSINE_DISTANCE)
                .dimensions(embeddingClient.dimensions())
                // 表结构交给框架建(幂等:CREATE ... IF NOT EXISTS)
                .initializeSchema(true)
                .build();
        // ⚠️ 建表是在 afterPropertiesSet() 里做的 —— 那是 Spring 的初始化回调,
        //    手工 new 出来的对象没人调它,得自己调一次(应用里由 Spring 调 ✓)
        vectorStore.afterPropertiesSet();
        return vectorStore;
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
                "SELECT count(*) FROM public." + TABLE_NAME + " WHERE metadata->>'mdStorageId' = ?",
                Long.class, String.valueOf(mdStorageId));
        return (count == null) ? 0L : count;
    }
}
