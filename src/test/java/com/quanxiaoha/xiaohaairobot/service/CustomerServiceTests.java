package com.quanxiaoha.xiaohaairobot.service;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.quanxiaoha.xiaohaairobot.MybatisTestSupport;
import com.quanxiaoha.xiaohaairobot.config.CustomerServiceProperties;
import com.quanxiaoha.xiaohaairobot.domain.dos.AiCustomerServiceMdStorageDO;
import com.quanxiaoha.xiaohaairobot.domain.mapper.AiCustomerServiceFileStorageMapper;
import com.quanxiaoha.xiaohaairobot.domain.mapper.AiCustomerServiceMdStorageMapper;
import com.quanxiaoha.xiaohaairobot.domain.mapper.AiCsKnowledgeBaseMapper;
import com.quanxiaoha.xiaohaairobot.support.KnowledgeBaseTestSupport;
import com.quanxiaoha.xiaohaairobot.domain.mapper.CustomerServiceFileListMapper;
import com.quanxiaoha.xiaohaairobot.domain.mapper.FileChunkInfoMapper;
import com.quanxiaoha.xiaohaairobot.enums.AiCustomerServiceMdStatusEnum;
import com.quanxiaoha.xiaohaairobot.enums.FileListStatusEnum;
import com.quanxiaoha.xiaohaairobot.enums.ResponseCodeEnum;
import com.quanxiaoha.xiaohaairobot.event.AiCustomerServiceMdReadyEvent;
import com.quanxiaoha.xiaohaairobot.exception.BizException;
import com.quanxiaoha.xiaohaairobot.model.vo.customer.MdDeleteReqVO;
import com.quanxiaoha.xiaohaairobot.model.vo.customer.MdFileListReqVO;
import com.quanxiaoha.xiaohaairobot.model.vo.customer.MdFileVO;
import com.quanxiaoha.xiaohaairobot.model.vo.customer.MdRemarkReqVO;
import com.quanxiaoha.xiaohaairobot.model.vo.customer.MdReVectorizeReqVO;
import com.quanxiaoha.xiaohaairobot.model.vo.customer.MdUploadRspVO;
import com.quanxiaoha.xiaohaairobot.support.FileChunkStore;
import com.quanxiaoha.xiaohaairobot.support.MarkdownFileStore;
import com.quanxiaoha.xiaohaairobot.support.StubEmbeddingClient;
import com.quanxiaoha.xiaohaairobot.support.StubEsChunkService;
import com.quanxiaoha.xiaohaairobot.support.VectorStoreTestSupport;
import com.quanxiaoha.xiaohaairobot.utils.PageResponse;
import com.quanxiaoha.xiaohaairobot.utils.Response;
import org.apache.ibatis.session.SqlSession;
import org.apache.ibatis.session.SqlSessionFactory;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.ai.document.Document;
import org.springframework.ai.vectorstore.VectorStore;
import org.springframework.mock.web.MockMultipartFile;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.SQLException;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * {@link CustomerServiceImpl} 的集成测试 —— 连的是真 PostgreSQL,文件落在临时目录。
 *
 * <p>验的是「上传一个 Markdown 问答文件」这件事的完整效果:文件落盘、记录入库、状态是「待处理」,
 * 以及各种该拒的场景真的拒了(拒了之后磁盘上也不能留下孤儿文件)。
 *
 * <p>⚠️ 每个用例结束都把造的记录删掉,不污染库里的存量数据。
 * (向量没有外键级联,得应用侧自己清 —— 见 {@code AiCustomerServiceMdStorageDO} 的说明。)
 */
class CustomerServiceTests {

    private static SqlSessionFactory factory;

    /** 文件存储的临时根目录 */
    @TempDir
    static Path tempDir;

    /** 本次测试造出来的记录 id(每个用例单独清) */
    private final List<Long> createdIds = new ArrayList<>();

    /** 发布出去的事件(录下来,好断言「上传完确实发了事件」) */
    private final List<Object> publishedEvents = new ArrayList<>();

    /** ES 桩(单测不许碰真的 ES)—— 断言「双删有没有发生」靠它 */
    private StubEsChunkService esChunkService;

    @BeforeAll
    static void setUp() throws Exception {
        // ⚠️ 先把测试向量表删掉:里面不能有上一次跑剩下来的东西
        //    (表结构也得跟着这次的维度重建 —— 生产表换了维度,老表就对不上了)
        VectorStoreTestSupport.dropTestTable();
        factory = MybatisTestSupport.sessionFactory();
    }

    @BeforeEach
    void resetIds() {
        createdIds.clear();
        publishedEvents.clear();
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
            session.getMapper(AiCustomerServiceMdStorageMapper.class)
                    .delete(new LambdaQueryWrapper<AiCustomerServiceMdStorageDO>()
                            .in(AiCustomerServiceMdStorageDO::getId, createdIds));
            session.commit();
        } finally {
            createdIds.clear();
        }
    }

    /** 用真 Mapper 搭一个 service(不依赖 Spring 代理,事务由测试自己 commit) */
    private CustomerService service(SqlSession session, long maxFileSize) {
        return service(session, maxFileSize, VectorStoreTestSupport.vectorStore(new StubEmbeddingClient(1024)));
    }

    /**
     * 用真 Mapper 搭一个 service —— 向量库由调用方给。
     *
     * <p>⚠️ 需要「先往向量库里塞点东西再删」的用例,得自己拿着向量库那个实例 ——
     * 这里面造一个和 service 用的是同一个。
     *
     * @param session     MyBatis 会话
     * @param maxFileSize 单文件大小上限
     * @param vectorStore 向量库
     * @return service
     */
    private CustomerService service(SqlSession session, long maxFileSize, VectorStore vectorStore) {
        CustomerServiceProperties properties = new CustomerServiceProperties();
        properties.setMdStoragePath(tempDir.toString());
        properties.setChunkStoragePath(tempDir.resolve("chunks").toString());
        properties.setMaxFileSize(maxFileSize);
        esChunkService = new StubEsChunkService();
        return new CustomerServiceImpl(
                session.getMapper(AiCustomerServiceMdStorageMapper.class),
                session.getMapper(AiCustomerServiceFileStorageMapper.class),
                session.getMapper(FileChunkInfoMapper.class),
                session.getMapper(CustomerServiceFileListMapper.class),
                new FileChunkStore(properties),
                new MarkdownFileStore(properties),
                // ⚠️ 向量库用真的(PGvector):删文件时要靠它把这个文件的向量清掉
                vectorStore,
                // ⚠️ ES 用桩:单测不许碰真的 ES(那台机器上的索引是给开发自测用的)
                esChunkService,
                // ⚠️ 事件发布器用桩:录下发了什么,好断言「上传完确实发了事件」。
                //    真跑起来时,订阅方(AiCustomerServiceMdReadyListener)会在自己的线程上向量化。
                publishedEvents::add,
                // ⚠️ 独立事务的那个 bean:单测里没有 Spring 代理,它的 @Transactional 不生效,
                //    「标记失败」就落在测试自己这个 SqlSession 上(测试最后 commit,效果一样)。
                new FileUploadTxService(session.getMapper(AiCustomerServiceFileStorageMapper.class)),
                // ⚠️ 知识库:请求里没带知识库 ID 时,文件落到「默认知识库」名下
                new KnowledgeBaseService(session.getMapper(AiCsKnowledgeBaseMapper.class)),
                properties);
    }

    /** 往向量库里塞一条属于这个文件的向量(模拟「向量化已完成」之后的样子) */
    private static void addVector(VectorStore vectorStore, long mdStorageId) {
        vectorStore.add(List.of(Document.builder()
                .id(UUID.randomUUID().toString())
                .text("测试知识块")
                .metadata(Map.of("mdStorageId", mdStorageId))
                .build()));
    }

    /**
     * 把文件的状态改成「已完成」—— 只有静止状态的文件才让删。
     *
     * <p>⚠️ <b>改完必须 {@code commit} + {@code clearCache}</b>:MyBatis 有一级缓存,
     * {@code selectById} 命中缓存就会拿到改之前的旧状态(「待处理」),
     * 于是删除被状态闸门拦下来 —— 测的就不是「删得掉」而是「缓存有多坑」了。
     * (生产环境没这个问题:一次请求一个 SqlSession,上传和删除不在同一个会话里。)
     *
     * @param session     MyBatis 会话
     * @param mdStorageId 文件 ID
     */
    private static void markCompleted(SqlSession session, long mdStorageId) {
        session.getMapper(AiCustomerServiceMdStorageMapper.class)
                .markCompleted(mdStorageId, AiCustomerServiceMdStorageMapper.STATUS_COMPLETED, 1, 1, "stub-model");
        session.commit();
        session.clearCache();
    }

    private static MockMultipartFile mdFile(String name, String content) {
        return new MockMultipartFile("file", name, "text/markdown",
                content.getBytes(StandardCharsets.UTF_8));
    }

    @Test
    @DisplayName("上传 Markdown → 文件落盘 + 记录入库,状态是「待处理」")
    void uploadSuccess() throws IOException {
        String content = "# 常见问题\n\n## 实战专栏是视频讲解的吗？\n\n是的。\n";
        try (SqlSession session = factory.openSession()) {
            CustomerService service = service(session, 1024 * 1024);

            Response<MdUploadRspVO> resp = service.uploadFile(mdFile("常见问题.md", content));
            session.commit();

            MdUploadRspVO vo = resp.getData();
            assertNotNull(vo, "出参里要带回落库那条记录");
            assertNotNull(vo.getId(), "主键要回填");
            assertEquals("常见问题.md", vo.getOriginalFileName());
            assertEquals(AiCustomerServiceMdStatusEnum.PENDING.getCode(), vo.getStatus());
            assertEquals("待处理", vo.getStatusDesc());
            assertEquals((long) content.getBytes(StandardCharsets.UTF_8).length, vo.getFileSize());
            createdIds.add(vo.getId());

            // 库里那一行
            AiCustomerServiceMdStorageDO record = session.getMapper(AiCustomerServiceMdStorageMapper.class)
                    .selectById(vo.getId());
            assertNotNull(record, "记录应该真的入库了");
            assertEquals("常见问题.md", record.getOriginalFileName());
            assertEquals(AiCustomerServiceMdStatusEnum.PENDING.getCode(), record.getStatus());
            assertEquals(Boolean.FALSE, record.getDeleted());
            // ⚠️ create_time / update_time 是数据库默认值填的,应用侧没管
            assertNotNull(record.getCreateTime(), "create_time 应该有数据库默认值");
            assertNotNull(record.getUpdateTime(), "update_time 应该有数据库默认值");
            // ⚠️ 没指定知识库 → 落到「默认知识库」名下(不是留 null):
            //    「不属于任何知识库」的文件按库过滤时会被一起挡掉,
            //    症状是「刚传上去的知识,选了知识库就问不到了」
            assertEquals(KnowledgeBaseTestSupport.defaultKbId(), record.getKbId());

            // 磁盘上那个文件
            Path stored = tempDir.resolve(record.getFilePath()).normalize();
            assertTrue(Files.isRegularFile(stored), "文件应该落在 " + record.getFilePath());
            assertEquals(content, Files.readString(stored, StandardCharsets.UTF_8), "落盘的内容要和上传的一致");
            // ⚠️ 落盘名是服务端生成的 UUID,不含原始文件名 —— 原始文件名是用户可控的
            assertFalse(record.getNewFileName().contains("常见问题"), "落盘名不该带用户输入的原始文件名");
        }
    }

    @Test
    @DisplayName("上传成功 → 发布「文件已就绪」事件,带着刚落库那条记录的 id 和路径")
    void uploadPublishesEvent() throws IOException {
        String content = "# 事件\n\n内容\n";
        try (SqlSession session = factory.openSession()) {
            CustomerService service = service(session, 1024 * 1024);
            Response<MdUploadRspVO> resp = service.uploadFile(mdFile("事件.md", content));
            session.commit();
            createdIds.add(resp.getData().getId());

            assertEquals(1, publishedEvents.size(), "上传成功应该发一个事件");
            assertInstanceOf(AiCustomerServiceMdReadyEvent.class, publishedEvents.get(0));
            AiCustomerServiceMdReadyEvent event = (AiCustomerServiceMdReadyEvent) publishedEvents.get(0);
            assertEquals(resp.getData().getId(), event.mdStorageId(), "事件要带着刚落库那条记录的 id");
            assertEquals("事件.md", event.originalFileName());
            assertNotNull(event.filePath());
        }
    }

    @Test
    @DisplayName("重新切分 → 状态打回「待处理」、块数清零,并发出就绪事件")
    void reVectorizeResetsToPending() throws IOException {
        String content = "# 常见问题\n\n## 退款政策\n\n7 天内可无理由退款。\n";
        try (SqlSession session = factory.openSession()) {
            CustomerService service = service(session, 1024 * 1024);
            Response<MdUploadRspVO> resp = service.uploadFile(mdFile("常见问题.md", content));
            session.commit();
            createdIds.add(resp.getData().getId());
            long id = resp.getData().getId();

            // 先把它处理完(模拟「向量化已完成」)
            markCompleted(session, id);
            publishedEvents.clear();

            Response<Boolean> re = service.reVectorize(MdReVectorizeReqVO.builder().id(id).build());
            session.commit();
            session.clearCache();

            assertTrue(re.getData(), "重新切分应该受理");
            AiCustomerServiceMdStorageDO record = session.getMapper(AiCustomerServiceMdStorageMapper.class)
                    .selectById(id);
            assertEquals(AiCustomerServiceMdStatusEnum.PENDING.getCode(), record.getStatus(),
                    "打回「待处理」,等异步线程领走");
            assertEquals(0, record.getChunkCount(), "上一次的块数是过期的,要清掉");
            assertEquals(0, record.getVectorCount(), "上一次的向量数也是过期的");
            assertEquals(1, publishedEvents.size(), "应该发就绪事件,好让订阅者立刻领走它");
            assertInstanceOf(AiCustomerServiceMdReadyEvent.class, publishedEvents.get(0));
        }
    }

    @Test
    @DisplayName("重新切分:还在处理中的文件 → 拒掉(会被处理两遍)")
    void reVectorizeRejectsProcessingFile() throws IOException {
        try (SqlSession session = factory.openSession()) {
            CustomerService service = service(session, 1024 * 1024);
            Response<MdUploadRspVO> resp = service.uploadFile(mdFile("常见问题.md", "# 常见问题\n\n内容\n"));
            session.commit();
            createdIds.add(resp.getData().getId());
            publishedEvents.clear();

            // ⚠️ 上传完的状态就是「待处理」—— 异步线程随时会来领它,
            //    这时候再排一次队就是让它被处理两遍
            BizException e = assertThrows(BizException.class,
                    () -> service.reVectorize(MdReVectorizeReqVO.builder().id(resp.getData().getId()).build()));
            assertEquals(ResponseCodeEnum.MD_FILE_CANT_RE_VECTOR.getErrorCode(), e.getErrorCode());
            assertTrue(publishedEvents.isEmpty(), "被拒了就不该发事件");
        }
    }

    @Test
    @DisplayName("重新切分:文件不存在 → 拒掉")
    void reVectorizeRejectsUnknownFile() {
        try (SqlSession session = factory.openSession()) {
            CustomerService service = service(session, 1024 * 1024);
            BizException e = assertThrows(BizException.class,
                    () -> service.reVectorize(MdReVectorizeReqVO.builder().id(999_999L).build()));
            assertEquals(ResponseCodeEnum.MD_FILE_NOT_FOUND.getErrorCode(), e.getErrorCode());
        }
    }

    @Test
    @DisplayName("上传被拒 → 不发事件(没入库的东西没资格通知别人)")
    void rejectedUploadPublishesNothing() {
        try (SqlSession session = factory.openSession()) {
            CustomerService service = service(session, 1024 * 1024);
            assertThrows(BizException.class,
                    () -> service.uploadFile(new MockMultipartFile("file", "空.md", "text/markdown", new byte[0])));
            assertTrue(publishedEvents.isEmpty(), "被拒的上传不该发事件");
        }
    }

    @Test
    @DisplayName("上传同一个文件两次 → 第二次拒掉(按内容 hash 判重),磁盘上不多出文件")
    void duplicateRejected() throws IOException {
        String content = "# 重复内容\n\n这是一份已经传过的文件。\n";
        try (SqlSession session = factory.openSession()) {
            CustomerService service = service(session, 1024 * 1024);

            Response<MdUploadRspVO> first = service.uploadFile(mdFile("常见问题.md", content));
            session.commit();
            createdIds.add(first.getData().getId());

            long filesBefore = countFiles();

            BizException e = assertThrows(BizException.class,
                    () -> service.uploadFile(mdFile("换个名字.md", content)));
            assertEquals(ResponseCodeEnum.MD_FILE_DUPLICATED.getErrorCode(), e.getErrorCode());
            session.commit();

            assertEquals(filesBefore, countFiles(), "被拒的重复上传不该在磁盘上留下文件");
        }
    }

    @Test
    @DisplayName("上传空文件 / 没传文件 → 拒掉")
    void emptyRejected() {
        try (SqlSession session = factory.openSession()) {
            CustomerService service = service(session, 1024 * 1024);

            BizException e1 = assertThrows(BizException.class,
                    () -> service.uploadFile(new MockMultipartFile("file", "空.md", "text/markdown", new byte[0])));
            assertEquals(ResponseCodeEnum.UPLOAD_FILE_EMPTY.getErrorCode(), e1.getErrorCode());

            BizException e2 = assertThrows(BizException.class, () -> service.uploadFile(null));
            assertEquals(ResponseCodeEnum.UPLOAD_FILE_EMPTY.getErrorCode(), e2.getErrorCode());
        }
    }

    @Test
    @DisplayName("上传白名单外的格式(.exe)→ 拒掉")
    void unsupportedTypeRejected() {
        try (SqlSession session = factory.openSession()) {
            CustomerService service = service(session, 1024 * 1024);

            BizException e = assertThrows(BizException.class,
                    () -> service.uploadFile(mdFile("漏洞.exe", "MZ binary")));
            assertEquals(ResponseCodeEnum.UNSUPPORTED_FILE_TYPE.getErrorCode(), e.getErrorCode());
        }
    }

    @Test
    @DisplayName("上传 PDF / Word / TXT → 格式受支持(能入库,状态是「待处理」)")
    void multiFormatAccepted() throws IOException {
        try (SqlSession session = factory.openSession()) {
            CustomerService service = service(session, 1024 * 1024);

            // ⚠️ PDF 的文件头得对得上(内容匹配那道检查)—— 这里只造一个最小的 PDF 头
            Response<MdUploadRspVO> pdf = service.uploadFile(
                    new MockMultipartFile("file", "常见问题.pdf", "application/pdf",
                            "%PDF-1.4\n%fake but enough\n%%EOF".getBytes(StandardCharsets.UTF_8)));
            session.commit();
            createdIds.add(pdf.getData().getId());
            assertEquals(AiCustomerServiceMdStatusEnum.PENDING.getCode(), pdf.getData().getStatus());

            // ⚠️ .docx 是个 zip(「PK\3\4」开头)
            Response<MdUploadRspVO> docx = service.uploadFile(
                    new MockMultipartFile("file", "常见问题.docx", "application/vnd.openxmlformats-officedocument"
                                    + ".wordprocessingml.document",
                            new byte[]{0x50, 0x4B, 0x03, 0x04, 0x00, 0x00}));
            session.commit();
            createdIds.add(docx.getData().getId());
            assertEquals(AiCustomerServiceMdStatusEnum.PENDING.getCode(), docx.getData().getStatus());

            // TXT 是纯文本,直接传
            Response<MdUploadRspVO> txt = service.uploadFile(
                    new MockMultipartFile("file", "常见问题.txt", "text/plain",
                            "加入星球都能享受哪些服务呀？".getBytes(StandardCharsets.UTF_8)));
            session.commit();
            createdIds.add(txt.getData().getId());
            assertEquals(AiCustomerServiceMdStatusEnum.PENDING.getCode(), txt.getData().getStatus());
        }
    }

    @Test
    @DisplayName("扩展名和内容对不上(.docx 改名成 .pdf)→ 拒掉,磁盘上不留文件")
    void contentMismatchRejected() throws IOException {
        try (SqlSession session = factory.openSession()) {
            CustomerService service = service(session, 1024 * 1024);

            long filesBefore = countFiles();

            // ⚠️ zip 的文件头,不是 PDF —— 扩展名骗人
            BizException e = assertThrows(BizException.class,
                    () -> service.uploadFile(
                            new MockMultipartFile("file", "假的.pdf", "application/pdf",
                                    new byte[]{0x50, 0x4B, 0x03, 0x04, 0x00, 0x00})));
            assertEquals(ResponseCodeEnum.FILE_CONTENT_MISMATCH.getErrorCode(), e.getErrorCode());

            assertEquals(filesBefore, countFiles(), "被拒的上传不该在磁盘上留下文件");
        }
    }

    @Test
    @DisplayName("二进制内容改个 .md 后缀传上来 → 拒掉,而且刚写的文件要被删掉")
    void binaryContentRejected() throws IOException {
        try (SqlSession session = factory.openSession()) {
            CustomerService service = service(session, 1024 * 1024);

            // ⚠️ 临时目录是 static 的,整个测试类共用一个 —— 别的用例留下的文件也在里面,
            //    所以只能比「上传前后」的差值,不能断言目录里一个文件都没有。
            long filesBefore = countFiles();

            // ① 整个文件里有 NUL 字节 —— 典型的二进制
            byte[] withNul = new byte[]{0x50, 0x4B, 0x03, 0x04, 0x00, 0x00, 0x00, 0x00};
            BizException e1 = assertThrows(BizException.class,
                    () -> service.uploadFile(
                            new MockMultipartFile("file", "假的.md", "text/markdown", withNul)));
            assertEquals(ResponseCodeEnum.FILE_NOT_TEXT.getErrorCode(), e1.getErrorCode());

            // ② ⚠️ 一个 NUL 都没有、但控制字符占满的文件 ——
            //    只看「文件头」的实现会把这个放过去(小随机文件里没有 NUL 的概率很高),
            //    靠的是「控制字符占比」这条判据。
            byte[] allControl = new byte[256];
            java.util.Arrays.fill(allControl, (byte) 0x01);
            BizException e2 = assertThrows(BizException.class,
                    () -> service.uploadFile(
                            new MockMultipartFile("file", "还是假的.md", "text/markdown", allControl)));
            assertEquals(ResponseCodeEnum.FILE_NOT_TEXT.getErrorCode(), e2.getErrorCode());

            // ③ 混合型:大部分是可打印字符,但控制字符占 10% —— 真实二进制文件的长相
            byte[] mixed = new byte[1000];
            java.util.Arrays.fill(mixed, (byte) 'A');
            for (int i = 0; i < 100; i++) {
                mixed[i * 10] = 0x01;
            }
            BizException e3 = assertThrows(BizException.class,
                    () -> service.uploadFile(
                            new MockMultipartFile("file", "混合的.md", "text/markdown", mixed)));
            assertEquals(ResponseCodeEnum.FILE_NOT_TEXT.getErrorCode(), e3.getErrorCode());

            assertEquals(filesBefore, countFiles(), "被拒的二进制上传不该在磁盘上留下文件");
        }
    }

    @Test
    @DisplayName("带少量控制字符的正常文本 → 别误伤(2% 的阈值是给正常文件留的余量)")
    void textWithFewControlCharsAccepted() throws IOException {
        // 1000 字节,里面 5 个控制字符(0.5%,远低于 2% 的阈值)
        byte[] content = new byte[1000];
        java.util.Arrays.fill(content, (byte) 'A');
        content[10] = 0x01;
        content[200] = 0x02;
        content[400] = 0x03;
        content[600] = 0x04;
        content[800] = 0x05;

        try (SqlSession session = factory.openSession()) {
            CustomerService service = service(session, 1024 * 1024);
            Response<MdUploadRspVO> resp = service.uploadFile(
                    new MockMultipartFile("file", "正常.md", "text/markdown", content));
            session.commit();
            createdIds.add(resp.getData().getId());
            assertEquals(1000, resp.getData().getFileSize());
        }
    }

    @Test
    @DisplayName("文件超过大小上限 → 拒掉")
    void tooLargeRejected() throws IOException {
        try (SqlSession session = factory.openSession()) {
            CustomerService service = service(session, 16);

            long filesBefore = countFiles();

            BizException e = assertThrows(BizException.class,
                    () -> service.uploadFile(mdFile("大文件.md", "这".repeat(100))));
            assertEquals(ResponseCodeEnum.UPLOAD_FILE_TOO_LARGE.getErrorCode(), e.getErrorCode());
            assertEquals(filesBefore, countFiles(), "超限的文件不该落盘");
        }
    }

    @Test
    @DisplayName("文件名带路径穿越 → 照样能上传,但落盘位置在根目录里(不跳出去)")
    void pathTraversalContained() throws IOException {
        String content = "# 穿越测试\n";
        try (SqlSession session = factory.openSession()) {
            CustomerService service = service(session, 1024 * 1024);

            Response<MdUploadRspVO> resp = service.uploadFile(
                    mdFile("../../../../evil.md", content));
            session.commit();
            createdIds.add(resp.getData().getId());

            AiCustomerServiceMdStorageDO record = session.getMapper(AiCustomerServiceMdStorageMapper.class)
                    .selectById(resp.getData().getId());
            Path stored = tempDir.resolve(record.getFilePath()).normalize();
            assertTrue(stored.startsWith(tempDir.normalize()), "落盘路径必须留在存储根目录里,不能被 ../ 带出去");
            assertTrue(Files.isRegularFile(stored), "文件应该确实落在根目录里");
        }
    }

    /** 统计存储目录里的文件数(递归) */
    private long countFiles() throws IOException {
        if (!Files.exists(tempDir)) {
            return 0;
        }
        try (var stream = Files.walk(tempDir)) {
            return stream.filter(Files::isRegularFile).count();
        }
    }

    @Test
    @DisplayName("文件列表 → 能查到刚上传的文件,带处理状态")
    void listFiles() {
        try (SqlSession session = factory.openSession()) {
            CustomerService service = service(session, 1024 * 1024);
            Response<MdUploadRspVO> uploaded = service.uploadFile(mdFile("常见问题.md", """
                # 常见问题
                
                内容
                """));
            session.commit();
            createdIds.add(uploaded.getData().getId());

            MdFileListReqVO req = new MdFileListReqVO();
            req.setSize(100);
            PageResponse<MdFileVO> listed = service.listFiles(req);
            session.commit();

            // ⚠️ data 是本页的数组,翻页信息在信封层 —— 和游标分页(CursorResponse)一个形状
            List<MdFileVO> files = listed.getData();
            assertNotNull(files);
            assertTrue(listed.getTotal() >= 1, "总数至少 1");
            assertEquals(100, listed.getSize());
            assertEquals(1, listed.getCurrent());
            // 总页数:前端直接拿去渲染翻页条,不用自己拿 total 除
            assertEquals((listed.getTotal() + listed.getSize() - 1) / listed.getSize(), listed.getPages(),
                    "总页数应该是 ceil(总数 / 每页条数)");
            assertTrue(files.stream()
                            .anyMatch(f -> uploaded.getData().getId().equals(f.getId())),
                    "刚上传的文件应该在列表里");
            // 状态要带上,前端不用再单独查一次
            MdFileVO found = files.stream()
                    .filter(f -> uploaded.getData().getId().equals(f.getId()))
                    .findFirst().orElseThrow();
            // ⚠️ 列表里的状态码是**列表统一的那一套**(0上传中 1待处理 2向量化中 3已完成 4失败),
            //    不是知识库文件表里的码值(待处理是 0)—— 见 FileListStatusEnum
            assertEquals(FileListStatusEnum.PENDING.getCode(), found.getStatus());
            assertEquals("待处理", found.getStatusDesc());
            // 这一行是「知识库文件」,不是「上传会话」—— 前端靠它决定走哪个删除接口
            assertEquals("file", found.getRecordType());
            // 文件大小:字节数 + 人类可读的那份,前端直接显示
            assertEquals(uploaded.getData().getFileSize(), found.getFileSize());
            assertNotNull(found.getFileSizeText(), "大小得有个人类可读的版本(比如 13.88 KB)");
            assertTrue(found.getFileSizeText().contains("B"), "人类可读的大小应该带单位:" + found.getFileSizeText());
        }
    }

    @Test
    @DisplayName("文件列表翻页 → 第 2 页拿的是下一页的数据,翻页信息在信封层")
    void listFilesPaging() {
        try (SqlSession session = factory.openSession()) {
            CustomerService service = service(session, 1024 * 1024);

            // 造 3 条(内容各不相同,别被判重挡掉)
            List<Long> ids = new ArrayList<>();
            for (int i = 1; i <= 3; i++) {
                Response<MdUploadRspVO> uploaded = service.uploadFile(mdFile("分页" + i + ".md",
                        "# 分页 " + i + "\n\n第 " + i + " 条内容\n"));
                session.commit();
                ids.add(uploaded.getData().getId());
                createdIds.add(uploaded.getData().getId());
            }

            MdFileListReqVO first = new MdFileListReqVO();
            first.setCurrent(1);
            first.setSize(2);
            PageResponse<MdFileVO> page1 = service.listFiles(first);
            session.commit();

            assertEquals(1, page1.getCurrent());
            assertEquals(2, page1.getSize());
            assertEquals(2, page1.getData().size(), "第一页只给 2 条");
            // ⚠️ 按创建时间倒序:刚传的最后一条排最前面
            assertEquals(ids.get(2), page1.getData().get(0).getId());
            assertEquals(ids.get(1), page1.getData().get(1).getId());

            MdFileListReqVO second = new MdFileListReqVO();
            second.setSize(2);
            second.setCurrent(2);
            PageResponse<MdFileVO> page2 = service.listFiles(second);
            session.commit();

            // ⚠️ 连的是共享开发库,别的文件也在列表里 —— 只断言「我造的那 3 条」的相对位置,
            //    不断言第 2 页一共有几条(那取决于库里还有多少别人的文件)
            assertEquals(2, page2.getCurrent());
            assertFalse(page2.getData().isEmpty(), "第二页该有东西");
            assertEquals(ids.get(0), page2.getData().get(0).getId(), "第二页第一条是我造的最老那条");
            // 两页不能重复
            assertTrue(page1.getData().stream().noneMatch(f -> ids.get(0).equals(f.getId())),
                    "第 1 页不该出现第 2 页的记录");
        }
    }

    @Test
    @DisplayName("条件查询 → 按文件名模糊查 + 按创建时间段查,总数也跟着过滤")
    void listFilesWithConditions() throws SQLException {
        try (SqlSession session = factory.openSession()) {
            CustomerService service = service(session, 1024 * 1024);

            // 三个文件名各不相同(内容也不同,别被判重挡掉)
            Response<MdUploadRspVO> jia = service.uploadFile(mdFile("条件查询甲.md", "# 甲\n\nA\n"));
            session.commit();
            Response<MdUploadRspVO> yi = service.uploadFile(mdFile("条件查询乙.md", "# 乙\n\nB\n"));
            session.commit();
            Response<MdUploadRspVO> caseProbe = service.uploadFile(mdFile("CaseProbe.md", "# C\n\nC\n"));
            session.commit();
            Long jiaId = jia.getData().getId();
            Long yiId = yi.getData().getId();
            Long caseId = caseProbe.getData().getId();
            createdIds.add(jiaId);
            createdIds.add(yiId);
            createdIds.add(caseId);

            // ── ① 文件名模糊查:「条件查询」命中甲和乙,别的文件不算 ──
            MdFileListReqVO byName = new MdFileListReqVO();
            byName.setSize(100);
            byName.setFileName("条件查询");
            PageResponse<MdFileVO> named = service.listFiles(byName);
            session.commit();
            assertTrue(named.getData().stream().anyMatch(f -> jiaId.equals(f.getId())), "甲应该被查到");
            assertTrue(named.getData().stream().anyMatch(f -> yiId.equals(f.getId())), "乙应该被查到");
            assertFalse(named.getData().stream().anyMatch(f -> caseId.equals(f.getId())), "CaseProbe 不该被查到");
            // ⚠️ **总数必须和过滤后的条数一致**:count 那条 SQL 少一个条件的话,
            //    分页条会说「共 30 条」,翻到底却只有 2 条。
            assertEquals(named.getData().size(), named.getTotal(),
                    "总数要按过滤后的条数算(count 和 list 的条件必须一致)");

            // ── ② 大小写不敏感:运营记的可能是「caseprobe」,库里是「CaseProbe.md」──
            MdFileListReqVO lowerCase = new MdFileListReqVO();
            lowerCase.setSize(100);
            lowerCase.setFileName("caseprobe");
            PageResponse<MdFileVO> cased = service.listFiles(lowerCase);
            session.commit();
            assertTrue(cased.getData().stream().anyMatch(f -> caseId.equals(f.getId())),
                    "文件名查询该忽略大小写");

            // ── ③ 空白 = 不过滤(前端可能传空串)──
            MdFileListReqVO blank = new MdFileListReqVO();
            blank.setSize(100);
            blank.setFileName("   ");
            PageResponse<MdFileVO> all = service.listFiles(blank);
            session.commit();
            assertTrue(all.getData().stream().anyMatch(f -> jiaId.equals(f.getId())), "空串不该过滤掉任何东西");
            assertTrue(all.getTotal() >= named.getTotal(), "不过滤时的总数不会比过滤后更小");

            // ── ④ 创建时间段 ──
            // ⚠️ **用数据库自己认的那个日期**:create_time 是 timestamptz,
            //    「哪一天」取决于会话时区 —— 从库里取 create_time::date 才不会有偏差。
            LocalDate day = pgDate(session, jiaId);

            MdFileListReqVO sameDay = new MdFileListReqVO();
            sameDay.setSize(100);
            sameDay.setFileName("条件查询甲");
            sameDay.setStartDate(day);
            sameDay.setEndDate(day);
            PageResponse<MdFileVO> onDay = service.listFiles(sameDay);
            session.commit();
            assertTrue(onDay.getData().stream().anyMatch(f -> jiaId.equals(f.getId())),
                    "起始=结束=当天,当天传的文件应该在(结束日期含当天)");

            // 结束日期往前挪一天 → 就不该命中了(证明结束日期这个边界真的在起作用)
            MdFileListReqVO beforeDay = new MdFileListReqVO();
            beforeDay.setSize(100);
            beforeDay.setFileName("条件查询甲");
            beforeDay.setEndDate(day.minusDays(1));
            PageResponse<MdFileVO> before = service.listFiles(beforeDay);
            session.commit();
            assertFalse(before.getData().stream().anyMatch(f -> jiaId.equals(f.getId())),
                    "结束日期在当天之前,不该命中");

            // 起始日期往后挪一天 → 同样不该命中
            MdFileListReqVO afterDay = new MdFileListReqVO();
            afterDay.setSize(100);
            afterDay.setFileName("条件查询甲");
            afterDay.setStartDate(day.plusDays(1));
            PageResponse<MdFileVO> after = service.listFiles(afterDay);
            session.commit();
            assertFalse(after.getData().stream().anyMatch(f -> jiaId.equals(f.getId())),
                    "起始日期在当天之后,不该命中");

            // 宽区间 → 该在
            MdFileListReqVO wide = new MdFileListReqVO();
            wide.setSize(100);
            wide.setFileName("条件查询甲");
            wide.setStartDate(LocalDate.of(2000, 1, 1));
            wide.setEndDate(LocalDate.of(2100, 1, 1));
            PageResponse<MdFileVO> wideResult = service.listFiles(wide);
            session.commit();
            assertTrue(wideResult.getData().stream().anyMatch(f -> jiaId.equals(f.getId())),
                    "宽区间该命中");
        }
    }

    /**
     * 取某个文件在**数据库会话时区**下的创建日期。
     *
     * <p>⚠️ 为什么不直接用 {@code Instant.now()} 换算:表里是 {@code timestamptz},
     *    「哪一天」取决于会话时区 —— 用库自己的 {@code create_time::date} 才不会有偏差。
     *
     * @param session MyBatis 会话
     * @param id      文件 id
     * @return 该文件创建那天的日期
     */
    private static LocalDate pgDate(SqlSession session, long id) throws SQLException {
        try (var st = session.getConnection().createStatement();
             var rs = st.executeQuery("SELECT create_time::date FROM t_ai_customer_service_md_storage WHERE id = " + id)) {
            assertTrue(rs.next(), "文件得在库里");
            return rs.getObject(1, java.sql.Date.class).toLocalDate();
        }
    }

    @Test
    @DisplayName("改备注 → remark 真的改了")
    void updateRemark() {
        try (SqlSession session = factory.openSession()) {
            CustomerService service = service(session, 1024 * 1024);
            Response<MdUploadRspVO> uploaded = service.uploadFile(mdFile("常见问题.md", """
                # 常见问题
                
                内容
                """));
            session.commit();
            createdIds.add(uploaded.getData().getId());

            MdRemarkReqVO req = new MdRemarkReqVO();
            req.setId(uploaded.getData().getId());
            req.setRemark("课程咨询常见问题");
            assertEquals(Boolean.TRUE, service.updateRemark(req).getData());
            session.commit();

            MdFileListReqVO listReq = new MdFileListReqVO();
            listReq.setSize(100);
            MdFileVO found = service.listFiles(listReq).getData().stream()
                    .filter(f -> uploaded.getData().getId().equals(f.getId()))
                    .findFirst().orElseThrow();
            assertEquals("课程咨询常见问题", found.getRemark());
        }
    }

    @Test
    @DisplayName("改不存在的文件 → 报错(业务异常码 20009)")
    void updateRemarkNotFound() {
        try (SqlSession session = factory.openSession()) {
            CustomerService service = service(session, 1024 * 1024);
            MdRemarkReqVO req = new MdRemarkReqVO();
            req.setId(999999999L);
            req.setRemark("x");
            BizException e = assertThrows(BizException.class, () -> service.updateRemark(req));
            assertEquals(ResponseCodeEnum.MD_FILE_NOT_FOUND.getErrorCode(), e.getErrorCode());
        }
    }

    @Test
    @DisplayName("删除文件 → 库里的行没了,磁盘上的文件也没了,向量也一起清了")
    void deleteFile() throws IOException {
        try (SqlSession session = factory.openSession()) {
            VectorStore vectorStore = VectorStoreTestSupport.vectorStore(new StubEmbeddingClient(1024));
            CustomerService service = service(session, 1024 * 1024, vectorStore);
            Response<MdUploadRspVO> uploaded = service.uploadFile(mdFile("待删除.md", """
                # 待删除

                内容
                """));
            session.commit();
            Long id = uploaded.getData().getId();

            // 记下磁盘路径,删完要确认文件真没了
            AiCustomerServiceMdStorageDO before = session.getMapper(AiCustomerServiceMdStorageMapper.class)
                    .selectById(id);
            Path onDisk = tempDir.resolve(before.getFilePath());
            assertTrue(Files.isRegularFile(onDisk), "上传后磁盘上应该有文件");

            // 造一条属于这个文件的向量:删文件时它也得跟着没
            addVector(vectorStore, id);
            assertEquals(1L, VectorStoreTestSupport.countVectors(id), "向量应该先写进去了");

            // ⚠ 只有「已完成」「失败」的文件能删 —— 先把状态改成「已完成」
            markCompleted(session, id);

            MdDeleteReqVO req = new MdDeleteReqVO();
            req.setId(id);
            assertEquals(Boolean.TRUE, service.deleteFile(req).getData());
            session.commit();

            assertNull(session.getMapper(AiCustomerServiceMdStorageMapper.class).selectById(id),
                    "库里的行应该没了");
            assertFalse(Files.exists(onDisk), "磁盘上的文件也该没了");
            assertEquals(0L, VectorStoreTestSupport.countVectors(id), "这个文件的向量也该一起清掉");
            // ⚠️ ES 里也要清:上传时写了一份,不清的话这些块照样会被关键词召回捞上来,
            //    照样会被当成引用出处给用户看(内容属于一个已经删掉的知识库文件)
            assertTrue(esChunkService.deleted().contains(id), "ES 里这个文件的块也该一起清掉");
        }
    }

    @Test
    @DisplayName("删除「待处理」「向量化中」的文件 → 拒掉(业务异常码 20010),文件原样留着")
    void deleteProcessingFileRejected() throws IOException {
        try (SqlSession session = factory.openSession()) {
            CustomerService service = service(session, 1024 * 1024);
            Response<MdUploadRspVO> uploaded = service.uploadFile(mdFile("处理中.md", """
                # 处理中

                内容
                """));
            session.commit();
            Long id = uploaded.getData().getId();
            createdIds.add(id);

            AiCustomerServiceMdStorageDO record = session.getMapper(AiCustomerServiceMdStorageMapper.class)
                    .selectById(id);
            Path onDisk = tempDir.resolve(record.getFilePath());

            MdDeleteReqVO req = new MdDeleteReqVO();
            req.setId(id);

            // ① 「待处理」(刚上传完的状态)
            BizException e1 = assertThrows(BizException.class, () -> service.deleteFile(req));
            assertEquals(ResponseCodeEnum.MD_FILE_CANT_DELETE.getErrorCode(), e1.getErrorCode());

            // ② 「向量化中」(异步线程已经领走了)
            session.getMapper(AiCustomerServiceMdStorageMapper.class).claimOne(id,
                    AiCustomerServiceMdStorageMapper.STATUS_PENDING,
                    AiCustomerServiceMdStorageMapper.STATUS_VECTORIZING);
            session.commit();
            session.clearCache();
            BizException e2 = assertThrows(BizException.class, () -> service.deleteFile(req));
            assertEquals(ResponseCodeEnum.MD_FILE_CANT_DELETE.getErrorCode(), e2.getErrorCode());

            // 拒了之后,库里那一行和磁盘上的文件都原样留着
            assertNotNull(session.getMapper(AiCustomerServiceMdStorageMapper.class).selectById(id),
                    "被拒的删除不该把记录删掉");
            assertTrue(Files.isRegularFile(onDisk), "被拒的删除不该把磁盘上的文件删掉");
        }
    }

    @Test
    @DisplayName("删除不存在的文件 → 报错")
    void deleteFileNotFound() {
        try (SqlSession session = factory.openSession()) {
            CustomerService service = service(session, 1024 * 1024);
            MdDeleteReqVO req = new MdDeleteReqVO();
            req.setId(999999999L);
            BizException e = assertThrows(BizException.class, () -> service.deleteFile(req));
            assertEquals(ResponseCodeEnum.MD_FILE_NOT_FOUND.getErrorCode(), e.getErrorCode());
        }
    }
}
