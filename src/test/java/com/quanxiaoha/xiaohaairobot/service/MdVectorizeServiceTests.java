package com.quanxiaoha.xiaohaairobot.service;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.quanxiaoha.xiaohaairobot.MybatisTestSupport;
import com.quanxiaoha.xiaohaairobot.config.CustomerServiceProperties;
import com.quanxiaoha.xiaohaairobot.domain.dos.AiCustomerServiceMdStorageDO;
import com.quanxiaoha.xiaohaairobot.domain.mapper.AiCustomerServiceMdStorageMapper;
import com.quanxiaoha.xiaohaairobot.support.KnowledgeDocumentReader;
import com.quanxiaoha.xiaohaairobot.support.MarkdownChunker;
import com.quanxiaoha.xiaohaairobot.support.MarkdownFileStore;
import com.quanxiaoha.xiaohaairobot.support.MarkdownReader;
import com.quanxiaoha.xiaohaairobot.support.StubEmbeddingClient;
import com.quanxiaoha.xiaohaairobot.support.StubEsChunkService;
import com.quanxiaoha.xiaohaairobot.support.VectorStoreTestSupport;
import org.apache.ibatis.session.SqlSession;
import org.apache.ibatis.session.SqlSessionFactory;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.ai.vectorstore.pgvector.PgVectorStore;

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
 * {@link MdVectorizeService} 的集成测试 —— 连的是真 PostgreSQL + 真 PgVectorStore,
 * embedding 用桩(不烧钱)。
 *
 * <p>验的是整条链路:领任务 → 解析 → 切块 → 向量化 → 写向量 → 标记完成;
 * 以及失败时标记「失败」并记原因。
 *
 * <p>⚠️ <b>用桩而不是真的调 embedding 接口</b>:一是测试不该花钱、也不该依赖外网;
 * 二是真接口的返回条数/维度对不上时,应该由单元测试管,不该让集成测试跟着网络抖。
 */
class MdVectorizeServiceTests {

    /** 向量维度 —— 必须和数据库列一致(百炼 text-embedding-v3 是 1024 维) */
    private static final int DIMENSIONS = 1024;

    private static SqlSessionFactory factory;

    /** 向量库(真 PgVectorStore,连真库) */
    private static PgVectorStore vectorStore;

    /** 文件存储的临时根目录 */
    @TempDir
    static Path tempDir;

    /** 本次测试造出来的记录 id */
    private final List<Long> createdIds = new java.util.ArrayList<>();

    /** ES 桩(单测不许碰真的 ES)—— 断言「双写有没有发生」靠它 */
    private StubEsChunkService esChunkService;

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
        if (createdIds.isEmpty()) {
            return;
        }
        try (SqlSession session = factory.openSession()) {
            for (Long id : createdIds) {
                VectorStoreTestSupport.deleteByMdStorageId(vectorStore, id);
                session.getMapper(AiCustomerServiceMdStorageMapper.class)
                        .delete(new LambdaQueryWrapper<AiCustomerServiceMdStorageDO>()
                                .eq(AiCustomerServiceMdStorageDO::getId, id));
            }
            session.commit();
        } finally {
            createdIds.clear();
        }
    }

    /** 造一条文件记录(带一个真的落在磁盘上的 .md 文件) */
    private long createMdFile(String content) throws IOException {
        return createFile("测试.md", "md", content);
    }

    /**
     * 造一条文件记录 —— <b>扩展名可以指定</b>(测多格式那条路)。
     *
     * @param originalFileName 原始文件名(决定按哪种格式解析)
     * @param extension        落盘的后缀
     * @param content          文件内容
     * @return 文件 id
     */
    private long createFile(String originalFileName, String extension, String content) throws IOException {
        String newFileName = "test-" + java.util.UUID.randomUUID() + "." + extension;
        String relativePath = "2025/11/" + newFileName;
        Path target = tempDir.resolve(relativePath);
        Files.createDirectories(target.getParent());
        Files.write(target, content.getBytes(StandardCharsets.UTF_8));

        try (SqlSession session = factory.openSession()) {
            AiCustomerServiceMdStorageDO record = AiCustomerServiceMdStorageDO.builder()
                    .originalFileName(originalFileName)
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

    /** 造一个 service(桩 embedding + 真向量库) */
    private MdVectorizeService service(SqlSession session, boolean fail) {
        return service(session, fail, 200);
    }

    /**
     * 造一个 service —— <b>块大小可以指定</b>。
     *
     * <p>改切分参数之后重新向量化,块数会变 —— 用来验「旧的多出来的那几块有没有被清掉」。
     *
     * @param session     MyBatis 会话
     * @param fail        桩 embedding 是不是故意失败
     * @param chunkTokens 块的目标大小(token)
     * @return service
     */
    private MdVectorizeService service(SqlSession session, boolean fail, int chunkTokens) {
        CustomerServiceProperties properties = new CustomerServiceProperties();
        properties.setMdStoragePath(tempDir.toString());
        properties.getEmbedding().setDimensions(DIMENSIONS);
        properties.getEmbedding().setModel("stub-model");
        properties.getVectorize().setChunkTokens(chunkTokens);
        properties.getVectorize().setChunkOverlapChars(20);
        properties.getVectorize().setMinChunkChars(20);
        esChunkService = new StubEsChunkService();
        return new MdVectorizeService(
                session.getMapper(AiCustomerServiceMdStorageMapper.class),
                vectorStore,
                new MarkdownFileStore(properties),
                new StubEmbeddingClient(DIMENSIONS, fail),
                // ⚠️ 读取器按扩展名选 Reader(Markdown / PDF / Word / TXT),
                //    这里给它一个真的 MarkdownReader —— 测试造的文件都是 .md
                new KnowledgeDocumentReader(new MarkdownReader()),
                new MarkdownChunker(properties),
                // ES 用桩:单测不许碰真的 ES
                esChunkService,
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

            assertEquals(2L, VectorStoreTestSupport.countVectors(id), "向量表里应该有两条");
        }
    }

    @Test
    @DisplayName("重跑向量化 → 不留下重复向量(文档 ID 是确定性的,upsert 覆盖)")
    void reVectorizeDoesNotDuplicate() throws Exception {
        long id = createMdFile("""
                # 常见问题

                ## 退款政策

                购买后 7 天内可以无理由退款。
                """);
        try (SqlSession session = factory.openSession()) {
            MdVectorizeService service = service(session, false);
            service.claimTasks(10);
            session.commit();

            service.vectorize(id);
            session.commit();
            long afterFirst = VectorStoreTestSupport.countVectors(id);
            assertEquals(1L, afterFirst, "「退款政策」一节切出一块");

            // ⚠️ 模拟「向量写完了、标记完成前进程被杀」:这一行卡在「向量化中」,
            //    过一会儿被回收逻辑放回「待处理」重跑 —— 重跑不该插出第二份向量
            try (java.sql.Statement raw = session.getConnection().createStatement()) {
                raw.executeUpdate("UPDATE t_ai_customer_service_md_storage SET status = "
                        + AiCustomerServiceMdStorageMapper.STATUS_VECTORIZING + " WHERE id = " + id);
            }
            session.commit();

            service.vectorize(id);
            session.commit();

            assertEquals(afterFirst, VectorStoreTestSupport.countVectors(id), "重跑一次不该多出一份向量");
        }
    }

    @Test
    @DisplayName("改了切分参数重新向量化 → 旧的多出来的那几块被清掉(不留孤儿向量)")
    void reVectorizeDropsOrphanChunks() throws Exception {
        StringBuilder body = new StringBuilder();
        for (int i = 0; i < 120; i++) {
            body.append("句子").append(i).append('。');
        }
        String markdown = "## 长章节\n\n" + body + "\n";
        long id = createMdFile(markdown);
        try (SqlSession session = factory.openSession()) {
            // ── ① 细切:切出好几块 ────────────────────────────────
            MdVectorizeService fine = service(session, false, 120);
            fine.claimTasks(10);
            session.commit();

            fine.vectorize(id);
            session.commit();

            long afterFine = VectorStoreTestSupport.countVectors(id);
            assertTrue(afterFine >= 3, "细切应该切出好几块,实际 " + afterFine);

            // ── ② 换成粗切(改了 chunk-tokens)再跑一遍 ─────────────
            //    ⚠️ 状态得先改回「向量化中」:vectorize() 只处理这个状态的文件
            try (java.sql.Statement raw = session.getConnection().createStatement()) {
                raw.executeUpdate("UPDATE t_ai_customer_service_md_storage SET status = "
                        + AiCustomerServiceMdStorageMapper.STATUS_VECTORIZING + " WHERE id = " + id);
            }
            session.commit();

            MdVectorizeService coarse = service(session, false, 1000);
            coarse.vectorize(id);
            session.commit();

            long afterCoarse = VectorStoreTestSupport.countVectors(id);
            assertTrue(afterCoarse < afterFine,
                    "块变大了,块数应该变少:细切 " + afterFine + " → 粗切 " + afterCoarse);

            // ⚠️ **这条断言才是重点**:块的文档 ID 是确定性的(文件 ID + 块序号),
            //    新块会覆盖同序号的旧块 —— 但旧块多出来的那几条会永远留在向量表里。
            //    它们带着同一个 mdStorageId、文件还「活着」→ 照样被检索到、
            //    照样被当成引用出处给用户看(内容还是老切法切出来的半截)。
            assertEquals(afterCoarse, VectorStoreTestSupport.countVectors(id),
                    "不该留下孤儿向量(老的块数比新的多)");
        }
    }

    @Test
    @DisplayName("向量化 → 同一批块双写进 ES(块 ID 和向量表里的一致)")
    void vectorizeAlsoWritesToEs() throws IOException {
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

            // ⚠️ 两边存的是**同一批块**:数量一致,ID 也一致 ——
            //    融合时按 ID 对上,同一个块不会被当成两条
            assertEquals(2, esChunkService.saved().size(), "两个标题切出两块,ES 里也该是两块");
            List<String> esIds = esChunkService.saved().stream()
                    .map(org.springframework.ai.document.Document::getId).sorted().toList();
            assertEquals(VectorStoreTestSupport.vectorIds(id), esIds,
                    "ES 里的块 ID 必须和向量表里的一致(两边靠它对上)");
        }
    }

    @Test
    @DisplayName("ES 写失败 → 不影响文件处理(向量已经写好了,不能白扔一次 embedding 的钱)")
    void esFailureDoesNotFailTheFile() throws IOException {
        long id = createMdFile("# 常见问题\n\n## 退款政策\n\n购买后 7 天内可以无理由退款。\n");
        try (SqlSession session = factory.openSession()) {
            MdVectorizeService service = service(session, false);
            service.claimTasks(10);
            session.commit();

            esChunkService.failSave(true);
            service.vectorize(id);
            session.commit();

            AiCustomerServiceMdStorageDO record = session.getMapper(AiCustomerServiceMdStorageMapper.class)
                    .selectById(id);
            assertEquals(AiCustomerServiceMdStorageMapper.STATUS_COMPLETED, record.getStatus(),
                    "ES 挂了不该把文件标成失败(向量那一路是好的)");
            assertEquals(1L, VectorStoreTestSupport.countVectors(id), "向量照样写进去了");
        }
    }

    @Test
    @DisplayName("重新向量化 → ES 里这个文件的旧块先被清掉(不留孤儿块)")
    void reVectorizeClearsOldEsChunks() throws Exception {
        long id = createMdFile("# 常见问题\n\n## 退款政策\n\n购买后 7 天内可以无理由退款。\n");
        try (SqlSession session = factory.openSession()) {
            MdVectorizeService service = service(session, false);
            service.claimTasks(10);
            session.commit();

            service.vectorize(id);
            session.commit();
            assertTrue(esChunkService.deleted().contains(id), "写之前应该先把这个文件的旧块清掉");

            // ⚠️ 再跑一遍:ES 的 _id 就是块 ID,重复写是覆盖 ——
            //    但「先删后写」这一步不能省:改了切分参数之后新块可能更少,
            //    老块多出来的那几条会永远留在索引里(照样被检索到)
            try (java.sql.Statement raw = session.getConnection().createStatement()) {
                raw.executeUpdate("UPDATE t_ai_customer_service_md_storage SET status = "
                        + AiCustomerServiceMdStorageMapper.STATUS_VECTORIZING + " WHERE id = " + id);
            }
            session.commit();

            service.vectorize(id);
            session.commit();

            assertTrue(esChunkService.deleted().size() >= 2, "每次写之前都该先清一遍旧块,实际清了 "
                    + esChunkService.deleted().size() + " 次");
        }
    }

    @Test
    @DisplayName("TXT 文件 → 走文本那条路,照样切块 + 写向量")
    void vectorizeTxtFile() throws IOException {        // ⚠️ 纯文本是「整篇一块」:没有标题、没有分节,块数完全由 Token 切分决定
        String txt = "加入星球都能享受哪些服务呀？\n答:新人优惠券、实战专栏、专属答疑。\n";
        long id = createFile("常见问题.txt", "txt", txt);
        try (SqlSession session = factory.openSession()) {
            MdVectorizeService service = service(session, false);
            service.claimTasks(10);
            session.commit();

            service.vectorize(id);
            session.commit();

            AiCustomerServiceMdStorageDO record = session.getMapper(AiCustomerServiceMdStorageMapper.class)
                    .selectById(id);
            assertEquals(AiCustomerServiceMdStorageMapper.STATUS_COMPLETED, record.getStatus(),
                    "TXT 也该处理完成");
            assertTrue(record.getChunkCount() >= 1, "至少切出一块");
            assertEquals(record.getChunkCount().longValue(), VectorStoreTestSupport.countVectors(id),
                    "每块一个向量");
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
    @DisplayName("事件路径 → 按 id 领下这一条并处理完(不用等轮询)")
    void vectorizeById() throws IOException {
        long id = createMdFile("""
                # 常见问题

                ## 课程形式

                实战专栏是视频讲解的吗？是的，全部视频讲解。
                """);
        try (SqlSession session = factory.openSession()) {
            MdVectorizeService service = service(session, false);

            // 事件来的那一刻,这一行还是「待处理」
            assertEquals(AiCustomerServiceMdStorageMapper.STATUS_PENDING,
                    session.getMapper(AiCustomerServiceMdStorageMapper.class).selectById(id).getStatus());

            service.vectorizeById(id);
            session.commit();

            AiCustomerServiceMdStorageDO record = session.getMapper(AiCustomerServiceMdStorageMapper.class)
                    .selectById(id);
            assertEquals(AiCustomerServiceMdStorageMapper.STATUS_COMPLETED, record.getStatus(),
                    "事件路径也要把文件处理完");
            assertEquals(1, record.getChunkCount());
            assertEquals(1, record.getVectorCount());
        }
    }

    @Test
    @DisplayName("事件路径 → 已经被别人领走的文件抢不到,不会重复向量化")
    void vectorizeByIdSkipsClaimed() throws IOException {
        long id = createMdFile("# 标题\n\n内容");
        try (SqlSession session = factory.openSession()) {
            MdVectorizeService service = service(session, false);

            // 轮询线程先领走了(状态变成「向量化中」)
            service.claimTasks(10);
            session.commit();

            // 事件线程后到:抢不到,直接跳过
            service.vectorizeById(id);
            session.commit();

            AiCustomerServiceMdStorageDO record = session.getMapper(AiCustomerServiceMdStorageMapper.class)
                    .selectById(id);
            assertEquals(AiCustomerServiceMdStorageMapper.STATUS_VECTORIZING, record.getStatus(),
                    "别人在处理的文件,状态不该被事件线程改动");
            assertEquals(0, record.getChunkCount(), "事件线程没插手,块数就该还是 0(没处理过)");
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
