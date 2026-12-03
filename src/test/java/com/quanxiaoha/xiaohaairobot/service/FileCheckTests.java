package com.quanxiaoha.xiaohaairobot.service;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.quanxiaoha.xiaohaairobot.MybatisTestSupport;
import com.quanxiaoha.xiaohaairobot.config.CustomerServiceProperties;
import com.quanxiaoha.xiaohaairobot.domain.dos.AiCustomerServiceFileStorageDO;
import com.quanxiaoha.xiaohaairobot.domain.dos.AiCustomerServiceMdStorageDO;
import com.quanxiaoha.xiaohaairobot.domain.dos.FileChunkInfoDO;
import com.quanxiaoha.xiaohaairobot.domain.mapper.AiCustomerServiceFileStorageMapper;
import com.quanxiaoha.xiaohaairobot.domain.mapper.AiCustomerServiceMdStorageMapper;
import com.quanxiaoha.xiaohaairobot.domain.mapper.AiCsKnowledgeBaseMapper;
import com.quanxiaoha.xiaohaairobot.support.KnowledgeBaseTestSupport;
import com.quanxiaoha.xiaohaairobot.domain.mapper.CustomerServiceFileListMapper;
import com.quanxiaoha.xiaohaairobot.domain.mapper.FileChunkInfoMapper;
import com.quanxiaoha.xiaohaairobot.enums.AiCustomerServiceFileStatusEnum;
import com.quanxiaoha.xiaohaairobot.enums.AiCustomerServiceMdStatusEnum;
import com.quanxiaoha.xiaohaairobot.enums.ResponseCodeEnum;
import com.quanxiaoha.xiaohaairobot.exception.BizException;
import com.quanxiaoha.xiaohaairobot.model.vo.customer.CheckFileReqVO;
import com.quanxiaoha.xiaohaairobot.model.vo.customer.CheckFileRspVO;
import com.quanxiaoha.xiaohaairobot.support.FileChunkStore;
import com.quanxiaoha.xiaohaairobot.support.MarkdownFileStore;
import com.quanxiaoha.xiaohaairobot.support.VectorStoreTestSupport;
import com.quanxiaoha.xiaohaairobot.support.StubEmbeddingClient;
import com.quanxiaoha.xiaohaairobot.support.StubEsChunkService;
import com.quanxiaoha.xiaohaairobot.utils.Response;
import org.apache.ibatis.session.SqlSession;
import org.apache.ibatis.session.SqlSessionFactory;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 「文件检查」(秒传 / 断点续传)的集成测试 —— 连的是真 PostgreSQL。
 *
 * <p>验的是三种结局:
 * <ul>
 *   <li>内容已在知识库里 → 秒传(不用传);</li>
 *   <li>有个传到一半的上传会话 → 断点续传(告诉前端哪几片传过了);</li>
 *   <li>什么都没有 → 从头传。</li>
 * </ul>
 *
 * <p>⚠️ 每个用例结束都把自己造的记录删掉,不污染库里的存量数据。
 */
class FileCheckTests {

    private static SqlSessionFactory factory;

    @TempDir
    static Path tempDir;

    /** 本次测试造出来的上传会话 id */
    private final List<Long> createdSessionIds = new ArrayList<>();

    /** 本次测试造出来的知识库文件 id */
    private final List<Long> createdMdIds = new ArrayList<>();

    @BeforeAll
    static void setUp() throws Exception {
        // ⚠️ 先把测试向量表删掉:里面不能有上一次跑剩下来的东西
        //    (表结构也得跟着这次的维度重建 —— 生产表换了维度,老表就对不上了)
        VectorStoreTestSupport.dropTestTable();
        factory = MybatisTestSupport.sessionFactory();
    }

    @AfterAll
    static void tearDown() {
        // ⚠️ 用完把测试向量表删掉 —— 不在用户的库里留东西
        VectorStoreTestSupport.dropTestTable();
    }

    @AfterEach
    void cleanUp() {
        try (SqlSession session = factory.openSession()) {
            // ⚠️ 顺序有讲究:分片行是外键指向会话的(ON DELETE CASCADE),
            //    删会话时分片会自动跟着没 —— 但这里还是先删分片,免得依赖级联的时机。
            if (!createdSessionIds.isEmpty()) {
                session.getMapper(FileChunkInfoMapper.class)
                        .delete(new LambdaQueryWrapper<FileChunkInfoDO>()
                                .in(FileChunkInfoDO::getFileId, createdSessionIds));
            }
            if (!createdSessionIds.isEmpty()) {
                session.getMapper(AiCustomerServiceFileStorageMapper.class)
                        .delete(new LambdaQueryWrapper<AiCustomerServiceFileStorageDO>()
                                .in(AiCustomerServiceFileStorageDO::getId, createdSessionIds));
            }
            if (!createdMdIds.isEmpty()) {
                session.getMapper(AiCustomerServiceMdStorageMapper.class)
                        .delete(new LambdaQueryWrapper<AiCustomerServiceMdStorageDO>()
                                .in(AiCustomerServiceMdStorageDO::getId, createdMdIds));
            }
            session.commit();
        }
        createdSessionIds.clear();
        createdMdIds.clear();
    }

    /** 用真 Mapper 搭一个 service(不依赖 Spring 代理) */
    private CustomerService service(SqlSession session) {
        CustomerServiceProperties properties = new CustomerServiceProperties();
        properties.setMdStoragePath(tempDir.toString());
        properties.setChunkStoragePath(tempDir.resolve("chunks").toString());
        return new CustomerServiceImpl(
                session.getMapper(AiCustomerServiceMdStorageMapper.class),
                session.getMapper(AiCustomerServiceFileStorageMapper.class),
                session.getMapper(FileChunkInfoMapper.class),
                session.getMapper(CustomerServiceFileListMapper.class),
                new FileChunkStore(properties),
                new MarkdownFileStore(properties),
                VectorStoreTestSupport.vectorStore(new StubEmbeddingClient(1024)),
                // ES 用桩:单测不许碰真的 ES
                new StubEsChunkService(),
                event -> {
                },
                // ⚠️ 独立事务的那个 bean:单测里没有 Spring 代理,它的 @Transactional 不生效,
                //    「标记失败」就落在测试自己这个 SqlSession 上(测试最后 commit,效果一样)。
                new FileUploadTxService(session.getMapper(AiCustomerServiceFileStorageMapper.class)),
                // ⚠️ 知识库:请求里没带知识库 ID 时,文件落到「默认知识库」名下
                new KnowledgeBaseService(session.getMapper(AiCsKnowledgeBaseMapper.class)),
                properties);
    }

    /** 造一条上传会话 */
    private AiCustomerServiceFileStorageDO newSession(SqlSession session, String md5, int totalChunks,
                                                     Integer status, Long kbId, Instant expireTime) {
        AiCustomerServiceFileStorageDO sessionDO = AiCustomerServiceFileStorageDO.builder()
                .uploadId(UUID.randomUUID().toString())
                .fileName("分片测试.md")
                .fileMd5(md5)
                .fileExt("md")
                .fileSize(1024L)
                .chunkSize(256L)
                .totalChunks(totalChunks)
                .uploadedChunks(0)
                .status(status)
                // ⚠️ 没指定知识库 → 默认知识库(线上也是这么落的):
                //    上传会话按 (MD5, 知识库) 定位,两边必须算成同一个,
                //    不然「文件检查」按默认库去找,压根找不到这个会话
                .kbId(kbId != null ? kbId : KnowledgeBaseTestSupport.defaultKbId())
                .userId(null)
                .deleted(false)
                .expireTime(expireTime)
                .build();
        session.getMapper(AiCustomerServiceFileStorageMapper.class).insert(sessionDO);
        session.commit();
        createdSessionIds.add(sessionDO.getId());
        return sessionDO;
    }

    /** 造一条分片记录 */
    private void newChunk(SqlSession session, AiCustomerServiceFileStorageDO sessionDO, int chunkNumber) {
        session.getMapper(FileChunkInfoMapper.class).insert(FileChunkInfoDO.builder()
                .fileId(sessionDO.getId())
                .uploadId(sessionDO.getUploadId())
                .fileMd5(sessionDO.getFileMd5())
                .chunkNumber(chunkNumber)
                .chunkPath("chunks/" + sessionDO.getFileMd5() + "/" + chunkNumber)
                .chunkSize(256L)
                .build());
        session.commit();
    }

    /** 造一条知识库文件记录(内容已经在库里了) */
    private void newMdRecord(SqlSession session, String md5, boolean deleted) {
        AiCustomerServiceMdStorageDO record = AiCustomerServiceMdStorageDO.builder()
                .originalFileName("秒传测试.md")
                .newFileName(UUID.randomUUID() + ".md")
                .filePath("2026/11/" + UUID.randomUUID() + ".md")
                .fileSize(1024L)
                .fileHash(UUID.randomUUID().toString().replace("-", ""))
                .fileMd5(md5)
                .status(AiCustomerServiceMdStatusEnum.COMPLETED.getCode())
                .deleted(deleted)
                .build();
        session.getMapper(AiCustomerServiceMdStorageMapper.class).insert(record);
        session.commit();
        createdMdIds.add(record.getId());
    }

    /** 造一个不会和别的用例撞上的 MD5 */
    private static String randomMd5() {
        return UUID.randomUUID().toString().replace("-", "");
    }

    private static CheckFileReqVO req(String md5, Long kbId) {
        CheckFileReqVO req = new CheckFileReqVO();
        req.setFileMd5(md5);
        req.setKbId(kbId);
        return req;
    }

    @Test
    @DisplayName("MD5 为空 → 报参数错(而不是甩一个 NPE 出去)")
    void blankMd5Rejected() {
        try (SqlSession session = factory.openSession()) {
            CustomerService service = service(session);
            BizException e = assertThrows(BizException.class, () -> service.checkFile(req("   ", null)));
            assertEquals(ResponseCodeEnum.PARAM_NOT_VALID.getErrorCode(), e.getErrorCode());
        }
    }

    @Test
    @DisplayName("库里什么都没有 → 从头传(exists=false, needUpload=true)")
    void brandNewFile() {
        String md5 = randomMd5();
        try (SqlSession session = factory.openSession()) {
            CustomerService service = service(session);
            CheckFileRspVO vo = service.checkFile(req(md5, null)).getData();
            assertFalse(vo.getExists(), "没有任何记录,不该说「已存在」");
            assertTrue(vo.getNeedUpload(), "没传过,当然要传");
            assertFalse(vo.getNeedMerge(), "没有会话,更没有「只差合并」这回事");
            // ⚠️ 列表永远不为 null —— 前端不用判空
            assertNotNull(vo.getUploadedChunks());
            assertTrue(vo.getUploadedChunks().isEmpty(), "没传过就没有已传的分片");
            assertNull(vo.getUploadId(), "还没开始传,没有会话可锁");
        }
    }

    @Test
    @DisplayName("内容已经在知识库里 → 秒传(不用传)")
    void instantUploadWhenContentKnown() {
        String md5 = randomMd5();
        try (SqlSession session = factory.openSession()) {
            newMdRecord(session, md5, false);
            CustomerService service = service(session);

            CheckFileRspVO vo = service.checkFile(req(md5, null)).getData();
            assertTrue(vo.getExists(), "内容在库里了,算已存在");
            assertFalse(vo.getNeedUpload(), "秒传:一个字节都不用再传");
            // ⚠️ 内容已经在知识库里了 → 什么都不用做,更不用「去合并」
            assertFalse(vo.getNeedMerge(), "已经在知识库里了,不用再合并一次");
            assertTrue(vo.getUploadedChunks().isEmpty());
        }
    }

    @Test
    @DisplayName("传了一半 → 断点续传(告诉前端哪几片已经传过了)")
    void resumeUpload() {
        String md5 = randomMd5();
        try (SqlSession session = factory.openSession()) {
            AiCustomerServiceFileStorageDO sessionDO = newSession(session, md5, 5,
                    AiCustomerServiceFileStatusEnum.UPLOADING.getCode(), null, null);
            // ⚠️ 分片序号从 0 开始(和前端切片的下标一致)
            newChunk(session, sessionDO, 0);
            newChunk(session, sessionDO, 2);
            session.clearCache();

            CustomerService service = service(session);
            CheckFileRspVO vo = service.checkFile(req(md5, null)).getData();
            assertTrue(vo.getExists(), "有上传会话,算已存在");
            assertTrue(vo.getNeedUpload(), "还有片没传,得接着传");
            // ⚠️ 还有片没传 → 先传片,合并是传完之后的事
            assertFalse(vo.getNeedMerge(), "还有片没传,现在谈不上合并");
            assertEquals(List.of(0, 2), vo.getUploadedChunks(), "已传的分片序号要原样告诉前端");
            assertEquals(5, vo.getTotalChunks());
            assertEquals(sessionDO.getUploadId(), vo.getUploadId(), "会话 ID 要给前端回传");
        }
    }

    @Test
    @DisplayName("分片都传完了 → 不用再传(前端直接去合并)")
    void allChunksUploaded() {
        String md5 = randomMd5();
        try (SqlSession session = factory.openSession()) {
            AiCustomerServiceFileStorageDO sessionDO = newSession(session, md5, 3,
                    AiCustomerServiceFileStatusEnum.UPLOADING.getCode(), null, null);
            for (int i = 0; i < 3; i++) {
                newChunk(session, sessionDO, i);
            }
            session.clearCache();

            CustomerService service = service(session);
            CheckFileRspVO vo = service.checkFile(req(md5, null)).getData();
            assertFalse(vo.getNeedUpload(), "片都齐了,不用再传");
            // ⚠️ **这一条就是那个 bug 的根**:片都齐了但还没合并,
            //    文件其实**还没进知识库** —— 必须明确告诉前端「去合并」。
            //    少了它,前端看到 needUpload=false 就当成秒传收工,
            //    合并那一步永远没人做 → 用户「上传成功了,列表里却查不到」。
            assertTrue(vo.getNeedMerge(), "⚠️ 片齐了没合并 → 必须报 needMerge,让前端去合并");
            assertEquals(List.of(0, 1, 2), vo.getUploadedChunks());
            assertEquals(3, vo.getTotalChunks());
        }
    }

    @Test
    @DisplayName("MD5 大写 → 一样能命中(前端可能传大写)")
    void uppercaseMd5IsMatched() {
        String md5 = randomMd5();
        try (SqlSession session = factory.openSession()) {
            newMdRecord(session, md5, false);
            CustomerService service = service(session);

            CheckFileRspVO vo = service.checkFile(req(md5.toUpperCase(), null)).getData();
            assertTrue(vo.getExists(), "大写 MD5 也该认出是同一个文件");
            assertFalse(vo.getNeedUpload());
        }
    }

    @Test
    @DisplayName("软删掉的知识库文件 → 不算秒传(文件已经没了,得重传)")
    void softDeletedRecordIsNotInstantUpload() {
        String md5 = randomMd5();
        try (SqlSession session = factory.openSession()) {
            newMdRecord(session, md5, true);
            CustomerService service = service(session);

            CheckFileRspVO vo = service.checkFile(req(md5, null)).getData();
            assertFalse(vo.getExists(), "软删的文件不该挡住重新上传");
            assertTrue(vo.getNeedUpload());
        }
    }

    @Test
    @DisplayName("过期的上传会话 → 当作没传过(分片迟早被清理,续传会续到一半才炸)")
    void expiredSessionIsIgnored() {
        String md5 = randomMd5();
        try (SqlSession session = factory.openSession()) {
            AiCustomerServiceFileStorageDO sessionDO = newSession(session, md5, 4,
                    AiCustomerServiceFileStatusEnum.UPLOADING.getCode(), null,
                    Instant.now().minus(1, ChronoUnit.HOURS));
            newChunk(session, sessionDO, 0);
            session.clearCache();

            CustomerService service = service(session);
            CheckFileRspVO vo = service.checkFile(req(md5, null)).getData();
            assertFalse(vo.getExists(), "过期会话不该被当成可续传的会话");
            assertTrue(vo.getNeedUpload());
            assertTrue(vo.getUploadedChunks().isEmpty());
        }
    }

    @Test
    @DisplayName("会话属于别的知识库 → 不能拿到它来续传(文件会挂到错的知识库下)")
    void sessionOfAnotherKbIsNotResumed() {
        String md5 = randomMd5();
        // ⚠️ kb_id 有外键指向 t_ai_cs_knowledge_base,只能用库里真有的 id;
        //    用一个不存在的 id 会直接撞外键约束,插不进去。
        //    而且这里要的是「**另一个**知识库」—— 默认知识库(code='default')
        //    正是「请求没带知识库 ID 时」要落到的那个,拿它当「别的库」就验不到隔离了。
        Long otherKbId = KnowledgeBaseTestSupport.createTemporary("别的知识库");
        try (SqlSession session = factory.openSession()) {
            AiCustomerServiceFileStorageDO sessionDO = newSession(session, md5, 3,
                    AiCustomerServiceFileStatusEnum.UPLOADING.getCode(), otherKbId, null);
            newChunk(session, sessionDO, 0);
            session.clearCache();

            CustomerService service = service(session);
            // 查询时不带 kbId(= 默认知识库),不该命中「另一个库」的那个会话
            CheckFileRspVO vo = service.checkFile(req(md5, null)).getData();
            assertFalse(vo.getExists(), "别的知识库的会话不该被拿来续传");
            assertTrue(vo.getNeedUpload());

            // 带上同一个 kbId 就该命中了
            CheckFileRspVO same = service.checkFile(req(md5, otherKbId)).getData();
            assertTrue(same.getExists(), "同一个知识库下的会话才认");
            assertEquals(List.of(0), same.getUploadedChunks());
        } finally {
            KnowledgeBaseTestSupport.delete(otherKbId);
        }
    }
}
