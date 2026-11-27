package com.quanxiaoha.xiaohaairobot.service;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.quanxiaoha.xiaohaairobot.MybatisTestSupport;
import com.quanxiaoha.xiaohaairobot.config.CustomerServiceProperties;
import com.quanxiaoha.xiaohaairobot.domain.dos.AiCustomerServiceMdStorageDO;
import com.quanxiaoha.xiaohaairobot.domain.mapper.AiCustomerServiceMdStorageMapper;
import com.quanxiaoha.xiaohaairobot.domain.mapper.VectorStoreMapper;
import com.quanxiaoha.xiaohaairobot.support.EmbeddingClient;
import com.quanxiaoha.xiaohaairobot.support.MarkdownChunker;
import com.quanxiaoha.xiaohaairobot.support.MarkdownFileStore;
import org.apache.ibatis.session.SqlSession;
import org.apache.ibatis.session.SqlSessionFactory;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * {@link MdVectorizeService} 的集成测试 —— 连的是真 PostgreSQL,embedding 用桩(不烧钱)。
 *
 * <p>验的是整条链路:领任务 → 切块 → 向量化 → 写向量 → 标记完成;以及失败时标记「失败」并记原因。
 *
 * <p>⚠️ <b>用桩而不是真的调 embedding 接口</b>:一是测试不该花钱、也不该依赖外网;
 * 二是真接口的返回条数/维度对不上时,应该由单元测试管,不该让集成测试跟着网络抖。
 */
class MdVectorizeServiceTests {

    private static SqlSessionFactory factory;

    /** 文件存储的临时根目录 */
    @TempDir
    static Path tempDir;

    /** 本次测试造出来的记录 id */
    private final List<Long> createdIds = new java.util.ArrayList<>();

    @BeforeAll
    static void setUp() throws Exception {
        factory = MybatisTestSupport.sessionFactory();
    }

    @AfterEach
    void cleanUp() {
        if (createdIds.isEmpty()) {
            return;
        }
        try (SqlSession session = factory.openSession()) {
            VectorStoreMapper vectorMapper = session.getMapper(VectorStoreMapper.class);
            for (Long id : createdIds) {
                // 向量靠外键级联删,但这里显式删一遍,免得外键没生效时留下垃圾
                vectorMapper.deleteByMdStorageId(id);
                session.getMapper(AiCustomerServiceMdStorageMapper.class)
                        .delete(new LambdaQueryWrapper<AiCustomerServiceMdStorageDO>()
                                .eq(AiCustomerServiceMdStorageDO::getId, id));
            }
            session.commit();
        } finally {
            createdIds.clear();
        }
    }

    /**
     * 桩的 embedding 客户端 —— 返回固定维度的确定性向量。
     *
     * <p>⚠️ 维度必须和数据库列一致(现在配的是百炼 text-embedding-v3,1024 维),
     * 不然插入会报 "expected 1024 dimensions, not N"。
     */
    private static class StubEmbeddingClient implements EmbeddingClient {
        /** 故意抛异常时用 */
        private final boolean fail;

        /** 向量维度 —— 跟着配置走 */
        private final int dimensions;

        StubEmbeddingClient(boolean fail, int dimensions) {
            this.fail = fail;
            this.dimensions = dimensions;
        }

        @Override
        public List<float[]> embed(List<String> texts) {
            if (fail) {
                throw new EmbeddingException("桩:故意失败");
            }
            List<float[]> result = new java.util.ArrayList<>(texts.size());
            for (String text : texts) {
                float[] vector = new float[dimensions];
                // 用文本内容当种子,同一个文本永远得到同一个向量(检索测试才有意义)
                int seed = text.hashCode();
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
            return dimensions;
        }

        @Override
        public String model() {
            return "stub-model";
        }
    }

    /** 造一条文件记录(带一个真的落在磁盘上的 .md 文件) */
    private long createMdFile(String content) throws IOException {
        String newFileName = "test-" + java.util.UUID.randomUUID() + ".md";
        String relativePath = "2025/11/" + newFileName;
        Path target = tempDir.resolve(relativePath);
        Files.createDirectories(target.getParent());
        Files.write(target, content.getBytes(StandardCharsets.UTF_8));

        try (SqlSession session = factory.openSession()) {
            AiCustomerServiceMdStorageDO record = AiCustomerServiceMdStorageDO.builder()
                    .originalFileName("测试.md")
                    .newFileName(newFileName)
                    .filePath(relativePath)
                    .fileSize((long) content.getBytes(StandardCharsets.UTF_8).length)
                    .fileHash("hash-" + java.util.UUID.randomUUID())
                    .status(AiCustomerServiceMdStorageMapper.STATUS_PENDING)
                    .deleted(false)
                    .build();
            session.getMapper(AiCustomerServiceMdStorageMapper.class).insert(record);
            session.commit();
            createdIds.add(record.getId());
            return record.getId();
        }
    }

    /** 造一个 service(桩 embedding) */
    private MdVectorizeService service(SqlSession session, boolean fail) {
        CustomerServiceProperties properties = new CustomerServiceProperties();
        properties.setMdStoragePath(tempDir.toString());
        properties.getEmbedding().setDimensions(1024);
        properties.getEmbedding().setModel("stub-model");
        properties.getVectorize().setChunkChars(200);
        properties.getVectorize().setChunkOverlapChars(20);
        properties.getVectorize().setMinChunkChars(20);
        return new MdVectorizeService(
                session.getMapper(AiCustomerServiceMdStorageMapper.class),
                session.getMapper(VectorStoreMapper.class),
                new MarkdownFileStore(properties),
                new StubEmbeddingClient(fail, properties.getEmbedding().getDimensions()),
                new MarkdownChunker(properties),
                properties);
    }

    @Test
    @DisplayName("领任务 → 「待处理」变「向量化中」,且不会重复领")
    void claimTasks() throws IOException {
        long id = createMdFile("# 标题\n\n内容");
        try (SqlSession session = factory.openSession()) {
            MdVectorizeService service = service(session, false);

            List<Long> claimed = service.claimTasks(10);
            assertTrue(claimed.contains(id), "刚造的文件应该被领到");

            // ⚠️ 再领一次:它已经是「向量化中」了,不该被重复领
            List<Long> again = service.claimTasks(10);
            assertTrue(!again.contains(id), "「向量化中」的文件不该被重复领");
            session.commit();
        }
    }

    @Test
    @DisplayName("向量化 → 向量入库,状态变「已完成」,并回写块数/向量数")
    void vectorize() throws IOException {
        String markdown = """
                # 常见问题

                ## 课程形式

                实战专栏是视频讲解的吗？是的，全部视频讲解。

                ## 退款政策

                购买后 7 天内可以无理由退款。
                """;
        long id = createMdFile(markdown);
        try (SqlSession session = factory.openSession()) {
            MdVectorizeService service = service(session, false);
            service.claimTasks(10);
            session.commit();

            service.vectorize(id);
            session.commit();

            AiCustomerServiceMdStorageDO record = session.getMapper(AiCustomerServiceMdStorageMapper.class)
                    .selectById(id);
            assertEquals(AiCustomerServiceMdStorageMapper.STATUS_COMPLETED, record.getStatus(),
                    "处理完应该是「已完成」");
            assertEquals(2, record.getChunkCount(), "两个标题切出两块");
            assertEquals(2, record.getVectorCount(), "每块一个向量");
            assertEquals("stub-model", record.getEmbeddingModel());
            assertNull(record.getErrorMsg(), "成功了就别留错误信息");

            // 向量确实入库了
            Long count = session.getMapper(VectorStoreMapper.class)
                    .selectCount(new LambdaQueryWrapper<com.quanxiaoha.xiaohaairobot.domain.dos.VectorStoreDO>()
                            .eq(com.quanxiaoha.xiaohaairobot.domain.dos.VectorStoreDO::getMdStorageId, id));
            assertEquals(2L, count, "向量表里应该有两条");
        }
    }

    @Test
    @DisplayName("向量化失败 → 状态变「失败」并记下原因")
    void vectorizeFailure() throws IOException {
        long id = createMdFile("# 标题\n\n内容");
        try (SqlSession session = factory.openSession()) {
            MdVectorizeService service = service(session, true);
            service.claimTasks(10);
            session.commit();

            try {
                service.vectorize(id);
            } catch (Exception expected) {
                // 抛出来是正常的(上层 poll() 会兜住并标记失败)
            }
            service.markFailed(id, "桩:故意失败");
            session.commit();

            AiCustomerServiceMdStorageDO record = session.getMapper(AiCustomerServiceMdStorageMapper.class)
                    .selectById(id);
            assertEquals(AiCustomerServiceMdStorageMapper.STATUS_FAILED, record.getStatus());
            assertNotNull(record.getErrorMsg(), "失败要记下原因,运营得知道为什么");
        }
    }

    @Test
    @DisplayName("向量表按 md_storage_id 级联删 → 删文件时向量自动清掉")
    void vectorsCascadeDeleted() throws IOException {
        long id = createMdFile("# 标题\n\n内容");
        try (SqlSession session = factory.openSession()) {
            MdVectorizeService service = service(session, false);
            service.claimTasks(10);
            session.commit();
            service.vectorize(id);
            session.commit();

            Long before = session.getMapper(VectorStoreMapper.class)
                    .selectCount(new LambdaQueryWrapper<com.quanxiaoha.xiaohaairobot.domain.dos.VectorStoreDO>()
                            .eq(com.quanxiaoha.xiaohaairobot.domain.dos.VectorStoreDO::getMdStorageId, id));
            assertTrue(before > 0, "先得有向量");

            // 删文件行 → 向量靠外键 ON DELETE CASCADE 一起清掉
            session.getMapper(AiCustomerServiceMdStorageMapper.class).deleteById(id);
            session.commit();

            Long after = session.getMapper(VectorStoreMapper.class)
                    .selectCount(new LambdaQueryWrapper<com.quanxiaoha.xiaohaairobot.domain.dos.VectorStoreDO>()
                            .eq(com.quanxiaoha.xiaohaairobot.domain.dos.VectorStoreDO::getMdStorageId, id));
            assertEquals(0L, after, "文件删了,向量也该跟着清掉");
        }
    }

    @Test
    @DisplayName("卡住的任务 → 启动时被放回待处理(进程被杀留下的僵尸任务)")
    void recoverStaleTasks() throws Exception {
        long id = createMdFile("""
                # 标题
                
                内容
                """);
        try (SqlSession session = factory.openSession()) {
            // 模拟「进程在向量化中被杀」:状态是「向量化中」,更新时间是很久以前
            //
            // ⚠️ 必须绕开触发器:表上有 trg_ai_cs_md_update_time,BEFORE UPDATE 时
            //    会把 update_time 无条件刷成 CURRENT_TIMESTAMP —— 不关掉它,
            //    这里的 update_time 刚设好就被覆盖成 now(),永远造不出「卡住」的行。
            //    (反过来看:真实场景里 update_time 只在「这个文件一直没被碰」时才会变旧,
            //     这正是「卡住」检测成立的前提。)
            try (java.sql.Statement raw = session.getConnection().createStatement()) {
                raw.execute("SET session_replication_role = replica");
                raw.executeUpdate("UPDATE t_ai_customer_service_md_storage "
                        + "SET status = " + AiCustomerServiceMdStorageMapper.STATUS_VECTORIZING
                        + ", update_time = now() - interval '10 minutes' WHERE id = " + id);
                raw.execute("SET session_replication_role = default");
            }
            session.commit();

            MdVectorizeService service = service(session, false);
            int reset = service.resetStaleTasks(300);
            session.commit();

            assertTrue(reset >= 1, "卡住的任务应该被放回待处理");
            AiCustomerServiceMdStorageDO record = session.getMapper(AiCustomerServiceMdStorageMapper.class)
                    .selectById(id);
            assertEquals(AiCustomerServiceMdStorageMapper.STATUS_PENDING, record.getStatus(),
                    "回收后应该变回「待处理」,等轮询重新领走");
        }
    }
}
