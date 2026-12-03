package com.quanxiaoha.xiaohaairobot.service;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.baomidou.mybatisplus.core.toolkit.Wrappers;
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
import com.quanxiaoha.xiaohaairobot.enums.FileListStatusEnum;
import com.quanxiaoha.xiaohaairobot.enums.ResponseCodeEnum;
import com.quanxiaoha.xiaohaairobot.exception.BizException;
import com.quanxiaoha.xiaohaairobot.model.vo.customer.CheckFileReqVO;
import com.quanxiaoha.xiaohaairobot.model.vo.customer.CheckFileRspVO;
import com.quanxiaoha.xiaohaairobot.model.vo.customer.ChunkUploadReqVO;
import com.quanxiaoha.xiaohaairobot.model.vo.customer.ChunkUploadRspVO;
import com.quanxiaoha.xiaohaairobot.model.vo.customer.MdDeleteReqVO;
import com.quanxiaoha.xiaohaairobot.model.vo.customer.MdFileListReqVO;
import com.quanxiaoha.xiaohaairobot.model.vo.customer.MdFileVO;
import com.quanxiaoha.xiaohaairobot.model.vo.customer.MergeFileReqVO;
import com.quanxiaoha.xiaohaairobot.model.vo.customer.MergeFileRspVO;
import com.quanxiaoha.xiaohaairobot.model.vo.customer.UploadDeleteReqVO;
import com.quanxiaoha.xiaohaairobot.support.FileChunkStore;
import com.quanxiaoha.xiaohaairobot.support.MarkdownFileStore;
import com.quanxiaoha.xiaohaairobot.support.StubEmbeddingClient;
import com.quanxiaoha.xiaohaairobot.support.StubEsChunkService;
import com.quanxiaoha.xiaohaairobot.support.VectorStoreTestSupport;
import com.quanxiaoha.xiaohaairobot.utils.Response;
import org.apache.ibatis.session.SqlSession;
import org.apache.ibatis.session.SqlSessionFactory;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.mock.web.MockMultipartFile;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 大文件分片上传(上传 → 合并)的集成测试 —— 连的是真 PostgreSQL,文件落在临时目录。
 *
 * <p>验的是整条链路:切好的片一片片传上来 → 合并 → 登记进知识库 → 触发向量化,
 * 以及那些「必须挡住」的场景(片没传完就合并、内容对不上、分片参数不合法)。
 *
 * <p>⚠️ 每个用例结束都把自己造的记录删掉,不污染库里的存量数据。
 */
class FileChunkTests {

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
            if (!createdSessionIds.isEmpty()) {
                session.getMapper(FileChunkInfoMapper.class)
                        .delete(new LambdaQueryWrapper<FileChunkInfoDO>()
                                .in(FileChunkInfoDO::getFileId, createdSessionIds));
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

    /** 用真 Mapper 搭一个 service(不依赖 Spring 代理,事务由测试自己 commit) */
    private CustomerService service(SqlSession session) {
        CustomerServiceProperties properties = new CustomerServiceProperties();
        properties.setMdStoragePath(tempDir.resolve("md").toString());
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
                // ⚠️ 事件发布器用桩:合并完会发「上传完成」事件,真跑起来会去调 embedding 接口
                event -> {
                },
                // ⚠️ 独立事务的那个 bean:单测里没有 Spring 代理,它的 @Transactional 不生效,
                //    「标记失败」就落在测试自己这个 SqlSession 上(测试最后 commit,效果一样)。
                new FileUploadTxService(session.getMapper(AiCustomerServiceFileStorageMapper.class)),
                // ⚠️ 知识库:请求里没带知识库 ID 时,文件落到「默认知识库」名下
                new KnowledgeBaseService(session.getMapper(AiCsKnowledgeBaseMapper.class)),
                properties);
    }

    /** 文件内容的 MD5(和前端算的是同一个) */
    private static String md5(byte[] content) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("MD5").digest(content));
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    /** 把内容切成若干片 */
    private static List<byte[]> split(byte[] content, int chunkSize) {
        List<byte[]> chunks = new ArrayList<>();
        for (int from = 0; from < content.length; from += chunkSize) {
            chunks.add(java.util.Arrays.copyOfRange(content, from, Math.min(content.length, from + chunkSize)));
        }
        return chunks;
    }

    /** 造一个「要上传的文件」—— 够大,能切成好几片 */
    private static byte[] content(String seed) {
        return ("# " + seed + "\n\n## 常见问题\n\n" + seed.repeat(60) + "\n").getBytes(StandardCharsets.UTF_8);
    }

    /** 传一片 */
    private ChunkUploadRspVO uploadChunk(CustomerService service, String md5, byte[] content,
                                          int chunkNumber, int totalChunks, int chunkSize, String fileName) {
        ChunkUploadReqVO req = ChunkUploadReqVO.builder()
                .fileMd5(md5)
                .chunkNumber(chunkNumber)
                .totalChunks(totalChunks)
                .fileSize((long) content.length)
                .chunkSize((long) chunkSize)
                .fileName(fileName)
                .kbId(null)
                .build();
        byte[] piece = java.util.Arrays.copyOfRange(content,
                chunkNumber * chunkSize, Math.min(content.length, (chunkNumber + 1) * chunkSize));
        Response<ChunkUploadRspVO> resp = service.uploadChunk(req,
                new MockMultipartFile("file", "chunk", "application/octet-stream", piece));
        return resp.getData();
    }

    @Test
    @DisplayName("传齐分片 → 合并 → 文件进了知识库,内容分毫不差,分片被清掉")
    void uploadAndMerge() throws Exception {
        byte[] content = content("完整链路");
        String md5 = md5(content);
        int chunkSize = 64;
        List<byte[]> pieces = split(content, chunkSize);

        try (SqlSession session = factory.openSession()) {
            CustomerService service = service(session);

            // 逐片上传(乱序传,后端得自己排好序)
            for (int i = pieces.size() - 1; i >= 0; i--) {
                ChunkUploadRspVO rsp = uploadChunk(service, md5, content, i, pieces.size(), chunkSize, "完整链路.md");
                assertNotNull(rsp.getUploadId());
                assertEquals(pieces.size(), rsp.getTotalChunks());
            }
            session.commit();

            // 合并
            MergeFileReqVO mergeReq = MergeFileReqVO.builder().fileMd5(md5).build();
            Response<MergeFileRspVO> merged = service.mergeFile(mergeReq);
            session.commit();

            MergeFileRspVO vo = merged.getData();
            assertNotNull(vo.getMdStorageId(), "合并后要有知识库文件 id");
            assertFalse(vo.getDuplicated(), "库里本来没有这份文件,不该算命中已有");
            assertEquals(AiCustomerServiceMdStatusEnum.PENDING.getCode(), vo.getStatus());
            createdMdIds.add(vo.getMdStorageId());

            // 库里的记录
            AiCustomerServiceMdStorageDO record = session.getMapper(AiCustomerServiceMdStorageMapper.class)
                    .selectById(vo.getMdStorageId());
            assertNotNull(record);
            assertEquals(md5, record.getFileMd5(), "⚠️ MD5 必须记下来 —— 不记的话以后秒传认不出它");
            assertEquals((long) content.length, record.getFileSize());
            assertEquals("完整链路.md", record.getOriginalFileName());

            // 磁盘上的文件 = 原始内容
            Path stored = tempDir.resolve("md").resolve(record.getFilePath()).normalize();
            assertTrue(Files.isRegularFile(stored), "合并后的文件应该落盘了");
            assertEquals(new String(content, StandardCharsets.UTF_8),
                    Files.readString(stored, StandardCharsets.UTF_8), "拼出来的内容要和原文件一字不差");

            // 会话推进到「已完成」
            AiCustomerServiceFileStorageDO sessionDO = session.getMapper(AiCustomerServiceFileStorageMapper.class)
                    .selectActiveByMd5(md5, null);
            assertNull(sessionDO, "合并完成后不该再有活跃会话(否则前端会拿它去续传)");
            createdSessionIds.addAll(sessionIdsByMd5(session, md5));

            // 分片清掉了
            assertEquals(0L, session.getMapper(FileChunkInfoMapper.class)
                    .countByFileId(createdSessionIds.get(createdSessionIds.size() - 1)));
            assertFalse(Files.exists(tempDir.resolve("chunks").resolve(session.getMapper(
                    AiCustomerServiceFileStorageMapper.class).selectListByMd5(md5).get(0).getUploadId())),
                    "分片目录应该被清掉了");
        }
    }

    @Test
    @DisplayName("分片传一个 PDF → 合并后落盘的后缀也是 .pdf(别一律存成 .md)")
    void uploadAndMergePdf() throws Exception {
        // ⚠️ 内容只要有 PDF 的文件头就行(合并这一步只查签名,不解析)
        byte[] content = "%PDF-1.7\n% 假的手册内容\n%%EOF\n".getBytes(StandardCharsets.UTF_8);
        String md5 = md5(content);
        int chunkSize = 16;
        List<byte[]> pieces = split(content, chunkSize);

        try (SqlSession session = factory.openSession()) {
            CustomerService service = service(session);

            for (int i = 0; i < pieces.size(); i++) {
                uploadChunk(service, md5, content, i, pieces.size(), chunkSize, "客服手册.pdf");
            }
            session.commit();

            Response<MergeFileRspVO> merged = service.mergeFile(
                    MergeFileReqVO.builder().fileMd5(md5).build());
            session.commit();

            MergeFileRspVO vo = merged.getData();
            assertNotNull(vo.getMdStorageId(), "合并后要有知识库文件 id");
            createdMdIds.add(vo.getMdStorageId());

            AiCustomerServiceMdStorageDO record = session.getMapper(AiCustomerServiceMdStorageMapper.class)
                    .selectById(vo.getMdStorageId());
            assertEquals("客服手册.pdf", record.getOriginalFileName());
            // ⚠️ 落盘的文件名后缀得跟着格式走 —— 磁盘上躺一个「.pdf」内容却是别的,
            //    以后谁按后缀去判断格式就全错了
            assertTrue(record.getNewFileName().endsWith(".pdf"),
                    "落盘后缀应该是 .pdf,实际:" + record.getNewFileName());

            Path stored = tempDir.resolve("md").resolve(record.getFilePath()).normalize();
            assertTrue(Files.isRegularFile(stored), "合并后的文件应该落盘了");
            assertEquals(new String(content, StandardCharsets.UTF_8),
                    Files.readString(stored, StandardCharsets.UTF_8), "拼出来的内容要和原文件一字不差");
        }
    }

    @Test
    @DisplayName("分片没传完就合并 → 报错(别拼出半截文件)")
    void mergeIncompleteRejected() {
        byte[] content = content("没传完");
        String md5 = md5(content);
        int chunkSize = 64;
        int total = split(content, chunkSize).size();

        try (SqlSession session = factory.openSession()) {
            CustomerService service = service(session);
            // 只传一半
            uploadChunk(service, md5, content, 0, total, chunkSize, "没传完.md");
            session.commit();
            createdSessionIds.addAll(sessionIdsByMd5(session, md5));

            MergeFileReqVO req = MergeFileReqVO.builder().fileMd5(md5).build();
            BizException e = assertThrows(BizException.class, () -> service.mergeFile(req));
            assertEquals(ResponseCodeEnum.CHUNK_INCOMPLETE.getErrorCode(), e.getErrorCode());
            session.commit();

            // 知识库里不能有半截文件
            assertNull(session.getMapper(AiCustomerServiceMdStorageMapper.class).selectByMd5(md5));
        }
    }

    @Test
    @DisplayName("合并两次 → 幂等(还是那一条记录,不会拼出第二个文件)")
    void mergeIsIdempotent() {
        byte[] content = content("幂等");
        String md5 = md5(content);
        int chunkSize = 64;
        List<byte[]> pieces = split(content, chunkSize);

        try (SqlSession session = factory.openSession()) {
            CustomerService service = service(session);
            for (int i = 0; i < pieces.size(); i++) {
                uploadChunk(service, md5, content, i, pieces.size(), chunkSize, "幂等.md");
            }
            session.commit();

            MergeFileReqVO req = MergeFileReqVO.builder().fileMd5(md5).build();
            MergeFileRspVO first = service.mergeFile(req).getData();
            session.commit();
            createdMdIds.add(first.getMdStorageId());
            createdSessionIds.addAll(sessionIdsByMd5(session, md5));

            // 再合并一次 —— 前端重试、用户手滑点两下
            MergeFileRspVO second = service.mergeFile(req).getData();
            session.commit();
            assertEquals(first.getMdStorageId(), second.getMdStorageId(), "重复合并不该产生第二条记录");
            assertTrue(second.getDuplicated(), "重复合并要标出「命中已有」");
        }
    }

    @Test
    @DisplayName("分片内容对不上 → 合并报错,知识库里不留下垃圾文件")
    void mergeChecksumMismatchRejected() {
        byte[] content = content("校验");
        // ⚠️ 前端报的 MD5 和实际传的内容对不上(比如前端算错了、或者传的不是同一个文件)
        String claimedMd5 = md5(content("另一个文件"));
        int chunkSize = 64;
        List<byte[]> pieces = split(content, chunkSize);

        try (SqlSession session = factory.openSession()) {
            CustomerService service = service(session);
            // 片传齐了,但 MD5 报的是另一个文件 → 合并后校验对不上
            for (int i = 0; i < pieces.size(); i++) {
                ChunkUploadReqVO req = ChunkUploadReqVO.builder()
                        .fileMd5(claimedMd5)
                        .chunkNumber(i)
                        .totalChunks(pieces.size())
                        .fileSize((long) content.length)
                        .chunkSize((long) chunkSize)
                        .fileName("校验.md")
                        .build();
                service.uploadChunk(req, new MockMultipartFile("file", "chunk", "application/octet-stream", pieces.get(i)));
            }
            session.commit();
            createdSessionIds.addAll(sessionIdsByMd5(session, claimedMd5));

            MergeFileReqVO mergeReq = MergeFileReqVO.builder().fileMd5(claimedMd5).build();
            BizException e = assertThrows(BizException.class, () -> service.mergeFile(mergeReq));
            assertEquals(ResponseCodeEnum.CHUNK_CHECKSUM_MISMATCH.getErrorCode(), e.getErrorCode());
            session.commit();

            // 知识库里不能有这条记录
            assertNull(session.getMapper(AiCustomerServiceMdStorageMapper.class).selectByMd5(claimedMd5));
        }
    }

    @Test
    @DisplayName("分片参数不合法(序号越界 / 总片数为 0)→ 拒掉")
    void invalidChunkParamsRejected() {
        byte[] content = content("参数");
        String md5 = md5(content);
        try (SqlSession session = factory.openSession()) {
            CustomerService service = service(session);

            // 序号 >= 总片数(内容切成 6 片,却报「一共 3 片」)
            BizException e1 = assertThrows(BizException.class,
                    () -> uploadChunk(service, md5, content, 5, 3, 64, "参数.md"));
            assertEquals(ResponseCodeEnum.CHUNK_PARAM_INVALID.getErrorCode(), e1.getErrorCode());

            // 总片数为 0
            ChunkUploadReqVO bad = ChunkUploadReqVO.builder()
                    .fileMd5(md5).chunkNumber(0).totalChunks(0)
                    .fileSize((long) content.length).chunkSize(64L).fileName("参数.md").build();
            BizException e2 = assertThrows(BizException.class,
                    () -> service.uploadChunk(bad, new MockMultipartFile("file", "c", "application/octet-stream", content)));
            assertEquals(ResponseCodeEnum.CHUNK_PARAM_INVALID.getErrorCode(), e2.getErrorCode());
            session.commit();
        }
    }

    @Test
    @DisplayName("断点续传 → 中断后补传缺的那片,合并照样成功")
    void resumeAfterInterrupt() {
        byte[] content = content("断点续传");
        String md5 = md5(content);
        int chunkSize = 64;
        List<byte[]> pieces = split(content, chunkSize);

        try (SqlSession session = factory.openSession()) {
            CustomerService service = service(session);
            // 先传前两片就「断了」
            uploadChunk(service, md5, content, 0, pieces.size(), chunkSize, "断点续传.md");
            uploadChunk(service, md5, content, 1, pieces.size(), chunkSize, "断点续传.md");
            session.commit();

            // 「文件检查」告诉前端:这两片传过了
            CheckFileReqVO checkReq = CheckFileReqVO.builder().fileMd5(md5).build();
            CheckFileRspVO checked = service.checkFile(checkReq).getData();
            assertTrue(checked.getNeedUpload(), "还有片没传,得接着传");
            assertEquals(List.of(0, 1), checked.getUploadedChunks());
            assertEquals(pieces.size(), checked.getTotalChunks());

            // 前端只补传缺的那几片
            for (int i = 2; i < pieces.size(); i++) {
                uploadChunk(service, md5, content, i, pieces.size(), chunkSize, "断点续传.md");
            }
            session.commit();

            CheckFileRspVO afterAll = service.checkFile(checkReq).getData();
            assertFalse(afterAll.getNeedUpload(), "片齐了,不用再传");
            assertEquals(pieces.size(), afterAll.getUploadedChunks().size());

            MergeFileReqVO mergeReq = MergeFileReqVO.builder().fileMd5(md5).build();
            MergeFileRspVO merged = service.mergeFile(mergeReq).getData();
            session.commit();
            createdMdIds.add(merged.getMdStorageId());
            createdSessionIds.addAll(sessionIdsByMd5(session, md5));
            assertNotNull(merged.getMdStorageId());
        }
    }

    @Test
    @DisplayName("片全传齐了但没合并(客户端在最后一步被打断)→ 文件检查要叫前端去合并,而不是当成秒传")
    void allChunksUploadedButNotMergedNeedsMerge() {
        byte[] content = content("只差合并");
        String md5 = md5(content);
        int chunkSize = 64;
        List<byte[]> pieces = split(content, chunkSize);

        try (SqlSession session = factory.openSession()) {
            CustomerService service = service(session);
            // 把所有片都传上去,但**不调合并** ——
            // 模拟客户端在「传完最后一片」和「调合并接口」之间刷新了页面/断了网。
            for (int i = 0; i < pieces.size(); i++) {
                uploadChunk(service, md5, content, i, pieces.size(), chunkSize, "只差合并.md");
            }
            session.commit();
            createdSessionIds.addAll(sessionIdsByMd5(session, md5));

            // ── 文件检查:必须明确说「片齐了,只差合并」 ──────────────
            CheckFileReqVO checkReq = CheckFileReqVO.builder().fileMd5(md5).build();
            CheckFileRspVO checked = service.checkFile(checkReq).getData();
            // ⚠️ 这一条是本用例的核心:少了 needMerge,前端看到 needUpload=false
            //    就会当成「秒传」直接收工 —— 合并那一步永远没人做,
            //    文件就进不了知识库(用户看到的是「上传成功了,列表里却查不到」)。
            assertTrue(checked.getNeedMerge(), "⚠️ 必须报 needMerge —— 否则前端会误判成秒传");
            assertFalse(checked.getNeedUpload(), "片都齐了,不用再传");
            assertEquals(pieces.size(), checked.getUploadedChunks().size(), "已传片数要对得上");
            assertNotNull(checked.getUploadId(), "会话 id 要给前端");
            assertNotNull(checked.getTotalChunks(), "总片数要给前端");

            // 还没合并 → 知识库里此刻**没有**这个文件
            assertNull(session.getMapper(AiCustomerServiceMdStorageMapper.class).selectByMd5(md5),
                    "还没合并,知识库里就不该有它");

            // ── 补一次合并 → 文件就进去了 ──────────────────────────
            MergeFileRspVO merged = service.mergeFile(MergeFileReqVO.builder().fileMd5(md5).build()).getData();
            session.commit();
            createdMdIds.add(merged.getMdStorageId());
            assertNotNull(merged.getMdStorageId(), "补合并之后文件就该进知识库");
            assertNotNull(session.getMapper(AiCustomerServiceMdStorageMapper.class).selectByMd5(md5),
                    "文件该在知识库里了");
        }
    }

    @Test
    @DisplayName("同一片重传 → 覆盖(不报错),计数不变")
    void reuploadSameChunk() {
        byte[] content = content("重传");
        String md5 = md5(content);
        int chunkSize = 64;
        List<byte[]> pieces = split(content, chunkSize);

        try (SqlSession session = factory.openSession()) {
            CustomerService service = service(session);
            ChunkUploadRspVO first = uploadChunk(service, md5, content, 0, pieces.size(), chunkSize, "重传.md");
            assertEquals(1, first.getUploadedChunks());

            // 同一片再传一次
            ChunkUploadRspVO again = uploadChunk(service, md5, content, 0, pieces.size(), chunkSize, "重传.md");
            session.commit();
            assertEquals(1, again.getUploadedChunks(), "同一片重传,已传片数不该变");
            assertEquals(first.getUploadId(), again.getUploadId(), "重传还是同一条会话");
            createdSessionIds.addAll(sessionIdsByMd5(session, md5));
        }
    }

    @Test
    @DisplayName("合并时命中库里已有的同一份文件 → 复用,不重复入库、不重复向量化")
    void mergeReusesExistingFile() {
        byte[] content = content("已有文件");
        String md5 = md5(content);
        int chunkSize = 64;
        List<byte[]> pieces = split(content, chunkSize);

        try (SqlSession session = factory.openSession()) {
            // 先造一条「库里已经有」的记录(模拟之前用整文件上传传过)
            AiCustomerServiceMdStorageDO existing = AiCustomerServiceMdStorageDO.builder()
                    .originalFileName("已有文件.md")
                    .newFileName("existing.md")
                    .filePath("2026/11/existing.md")
                    .fileSize((long) content.length)
                    .fileHash(sha256(content))
                    .fileMd5(md5)
                    .status(AiCustomerServiceMdStatusEnum.COMPLETED.getCode())
                    .deleted(false)
                    .build();
            session.getMapper(AiCustomerServiceMdStorageMapper.class).insert(existing);
            session.commit();
            createdMdIds.add(existing.getId());

            CustomerService service = service(session);
            for (int i = 0; i < pieces.size(); i++) {
                uploadChunk(service, md5, content, i, pieces.size(), chunkSize, "已有文件.md");
            }
            session.commit();

            MergeFileReqVO req = MergeFileReqVO.builder().fileMd5(md5).build();
            MergeFileRspVO merged = service.mergeFile(req).getData();
            session.commit();

            assertTrue(merged.getDuplicated(), "该标出命中了已有文件");
            assertEquals(existing.getId(), merged.getMdStorageId(), "要复用那一条,不能再建一条");
            createdSessionIds.addAll(sessionIdsByMd5(session, md5));

            // 库里只有一条
            long count = session.getMapper(AiCustomerServiceMdStorageMapper.class)
                    .selectList(new LambdaQueryWrapper<AiCustomerServiceMdStorageDO>()
                            .eq(AiCustomerServiceMdStorageDO::getFileMd5, md5)).size();
            assertEquals(1L, count, "不该多出第二条记录");
        }
    }

    @Test
    @DisplayName("过期会话 → 清理任务把它连同分片一起回收")
    void expiredSessionIsCleanedUp() {
        byte[] content = content("清理");
        String md5 = md5(content);
        try (SqlSession session = factory.openSession()) {
            CustomerService service = service(session);
            uploadChunk(service, md5, content, 0, 3, 64, "清理.md");
            session.commit();
            createdSessionIds.addAll(sessionIdsByMd5(session, md5));

            // 把过期时间往前拨
            session.getMapper(AiCustomerServiceFileStorageMapper.class).update(null,
                    Wrappers.<AiCustomerServiceFileStorageDO>lambdaUpdate()
                            .eq(AiCustomerServiceFileStorageDO::getFileMd5, md5)
                            .set(AiCustomerServiceFileStorageDO::getExpireTime,
                                    java.time.Instant.now().minusSeconds(3600)));
            session.commit();

            FileChunkCleanupService cleanup = new FileChunkCleanupService(
                    session.getMapper(AiCustomerServiceFileStorageMapper.class),
                    session.getMapper(FileChunkInfoMapper.class),
                    new FileChunkStore(properties()),
                    properties());
            int cleaned = cleanup.cleanupExpired(10);
            session.commit();
            assertEquals(1, cleaned, "过期会话该被清掉");

            assertTrue(session.getMapper(AiCustomerServiceFileStorageMapper.class)
                            .selectListByMd5(md5).isEmpty(),
                    "会话行该没了 —— 不清理的话它会一直占着唯一索引,同一份文件再也传不了");
        }
    }

    /** 测试用的配置(分片目录指到临时目录) */
    private static CustomerServiceProperties properties() {
        CustomerServiceProperties properties = new CustomerServiceProperties();
        properties.setMdStoragePath(tempDir.resolve("md").toString());
        properties.setChunkStoragePath(tempDir.resolve("chunks").toString());
        return properties;
    }

    @Test
    @DisplayName("孤儿分片目录(库里没背书)→ 扫目录清理把它删掉")
    void orphanChunkDirIsRemoved() throws Exception {
        Path chunkRoot = tempDir.resolve("chunks");
        // 造一个「磁盘上有、库里没有」的目录:会话行被删了 / 事务回滚了,都会留下这种
        String orphanId = "orphan-" + UUID.randomUUID();
        Path orphanDir = chunkRoot.resolve(orphanId);
        Files.createDirectories(orphanDir);
        Files.writeString(orphanDir.resolve("0.part"), "没人要的碎片");
        // 目录很久没动过了(超过宽限期)
        Files.setLastModifiedTime(orphanDir, java.nio.file.attribute.FileTime.from(
                java.time.Instant.now().minus(3, java.time.temporal.ChronoUnit.HOURS)));

        try (SqlSession session = factory.openSession()) {
            FileChunkCleanupService cleanup = new FileChunkCleanupService(
                    session.getMapper(AiCustomerServiceFileStorageMapper.class),
                    session.getMapper(FileChunkInfoMapper.class),
                    new FileChunkStore(properties()),
                    properties());
            int removed = cleanup.cleanupOrphanDirs(60 * 60 * 1000L);
            session.commit();
            // ⚠️ 临时目录是 static 的,同一个测试类里别的用例留下的孤儿目录也会被这一趟清掉 ——
            //    所以只断言「我这个孤儿目录没了」,不去数总数。
            assertTrue(removed >= 1, "没人背书的目录该被清掉");
            assertFalse(Files.exists(orphanDir), "孤儿目录应该没了 —— 不清的话磁盘会一直攒垃圾");
        }
    }

    @Test
    @DisplayName("正在上传的会话 → 它的分片目录不能被误删")
    void liveChunkDirIsKept() throws Exception {
        byte[] content = content("正在上传");
        String md5 = md5(content);
        try (SqlSession session = factory.openSession()) {
            CustomerService service = service(session);
            ChunkUploadRspVO uploaded = uploadChunk(service, md5, content, 0, 3, 64, "正在上传.md");
            session.commit();
            createdSessionIds.addAll(sessionIdsByMd5(session, md5));

            Path liveDir = tempDir.resolve("chunks").resolve(uploaded.getUploadId());
            assertTrue(Files.isDirectory(liveDir), "分片目录应该在那儿");

            FileChunkCleanupService cleanup = new FileChunkCleanupService(
                    session.getMapper(AiCustomerServiceFileStorageMapper.class),
                    session.getMapper(FileChunkInfoMapper.class),
                    new FileChunkStore(properties()),
                    properties());
            // 宽限期给 0 —— 最狠的情况下也不该删掉还有会话背书的目录
            cleanup.cleanupOrphanDirs(0);
            session.commit();
            assertTrue(Files.isDirectory(liveDir), "正在上传的分片目录必须留着");
            assertTrue(new FileChunkStore(properties()).listSessionIds().contains(uploaded.getUploadId()),
                    "有活着的会话背书,这个目录不该被当成孤儿");
        }
    }

    @Test
    @DisplayName("刚建出来的孤儿目录(宽限期内)→ 先放过,别把正在进行的上传误删")
    void freshOrphanDirIsKept() throws Exception {
        Path chunkRoot = tempDir.resolve("chunks");
        String freshId = "fresh-" + UUID.randomUUID();
        Path freshDir = chunkRoot.resolve(freshId);
        Files.createDirectories(freshDir);
        Files.writeString(freshDir.resolve("0.part"), "正在传的碎片");

        try (SqlSession session = factory.openSession()) {
            FileChunkCleanupService cleanup = new FileChunkCleanupService(
                    session.getMapper(AiCustomerServiceFileStorageMapper.class),
                    session.getMapper(FileChunkInfoMapper.class),
                    new FileChunkStore(properties()),
                    properties());
            // 宽限期一小时 —— 刚建的目录在宽限期内
            int removed = cleanup.cleanupOrphanDirs(60 * 60 * 1000L);
            session.commit();
            assertEquals(0, removed, "宽限期内不该删");
            assertTrue(Files.isDirectory(freshDir), "刚建出来的目录要留着(可能是会话行还没提交)");
        }
    }

    /** 内容 SHA-256 */
    private static String sha256(byte[] content) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(content));
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    /** 按 MD5 找出这次测试造出来的会话 id */
    private static List<Long> sessionIdsByMd5(SqlSession session, String md5) {
        return session.getMapper(AiCustomerServiceFileStorageMapper.class).selectListByMd5(md5)
                .stream().map(AiCustomerServiceFileStorageDO::getId).toList();
    }

    // ────────────────────────────────────────────────────────────────
    // 下面这几个用例盯的是「并行上传 / 事务回滚」这两类坑 ——
    // 它们在正常路径下看不见,一旦踩中就是「上传到一半卡死,谁也救不回来」。
    // ────────────────────────────────────────────────────────────────

    @Test
    @DisplayName("坑位被一条过期会话占着 → 清掉它重建,这份文件照样传得上去")
    void expiredSessionBlockingNewUploadIsReclaimed() {
        byte[] content = content("过期占位");
        String md5 = md5(content);
        int chunkSize = 64;
        List<byte[]> pieces = split(content, chunkSize);

        try (SqlSession session = factory.openSession()) {
            // 造一条「已经过期、但状态还是上传中」的会话 ——
            // 它正好占着唯一索引 uk_file_storage_active_md5 的坑位
            AiCustomerServiceFileStorageDO stale = AiCustomerServiceFileStorageDO.builder()
                    .uploadId(UUID.randomUUID().toString())
                    .fileName("过期占位.md")
                    .fileMd5(md5)
                    .fileExt("md")
                    .fileSize((long) content.length)
                    .chunkSize((long) chunkSize)
                    .totalChunks(pieces.size())
                    .uploadedChunks(1)
                    .status(AiCustomerServiceFileStatusEnum.UPLOADING.getCode())
                    // ⚠️ 默认知识库(线上也是这么落的):上传会话按 (MD5, 知识库) 定位,
                    //    这条「占坑」的会话必须和新上传落在同一个库,才谈得上「占坑」
                    .kbId(KnowledgeBaseTestSupport.defaultKbId())
                    .userId(null)
                    .deleted(false)
                    // ⚠️ 已经过期 —— 「文件检查」会把它过滤掉,但它照样占着坑位
                    .expireTime(java.time.Instant.now().minusSeconds(3600))
                    .build();
            session.getMapper(AiCustomerServiceFileStorageMapper.class).insert(stale);
            session.commit();
            createdSessionIds.add(stale.getId());
            // ⚠️ **把整个 MD5 底下的会话都登记上**:这个用例会「清掉过期的那条、重建一条新的」,
            //    新建的那条如果不登记,每跑一次测试就往库里留一行垃圾。
            createdSessionIds.addAll(sessionIdsByMd5(session, md5));

            // ⚠️ 这一步是本用例的核心:建会话时插入会撞上那条过期会话占着的唯一索引。
            //    以前这里是「捕获唯一键异常 → 再查一次」,而 PostgreSQL 里一条语句违反约束后
            //    **整个事务就被作废了** —— 那句「再查一次」必然报
            //    "current transaction is aborted",于是并行上传时第二个请求直接 500。
            //    现在靠 ON CONFLICT DO NOTHING 判重:不抛异常、事务不受影响,
            //    发现占坑的那条过期了 → 清掉它 → 重新建一条干净的。
            CustomerService service = service(session);
            ChunkUploadRspVO rsp = uploadChunk(service, md5, content, 0, pieces.size(), chunkSize, "过期占位.md");
            session.commit();
            // ⚠️ 新建的那条会话也要登记 —— 不登记的话,每跑一次测试就往库里留一行垃圾
            createdSessionIds.addAll(sessionIdsByMd5(session, md5));

            assertNotNull(rsp.getUploadId(), "应该建出一条新的会话");
            assertNotEquals(stale.getUploadId(), rsp.getUploadId(), "不该继续用那条过期的会话");
            // 过期的老会话被清掉了(否则它会一直占着坑位)
            assertNull(session.getMapper(AiCustomerServiceFileStorageMapper.class)
                    .selectById(stale.getId()), "占坑的过期会话该被清掉");
            // 新会话能一路走到合并
            for (int i = 1; i < pieces.size(); i++) {
                uploadChunk(service, md5, content, i, pieces.size(), chunkSize, "过期占位.md");
            }
            session.commit();
            MergeFileRspVO merged = service.mergeFile(
                    MergeFileReqVO.builder().fileMd5(md5).build()).getData();
            session.commit();
            createdMdIds.add(merged.getMdStorageId());
            assertNotNull(merged.getMdStorageId());
        }
    }

    @Test
    @DisplayName("合并校验不通过 → 失败记录要留下(独立事务),会话不能一直卡在「上传中」")
    void checksumMismatchRecordsFailureOutsideTheRollback() throws Exception {
        byte[] content = content("校验失败");
        // ⚠️ 前端报的 MD5 和实际传的内容对不上
        String claimedMd5 = md5(content("另一个文件"));
        int chunkSize = 64;
        List<byte[]> pieces = split(content, chunkSize);

        try (SqlSession upload = factory.openSession()) {
            CustomerService service = service(upload);
            for (int i = 0; i < pieces.size(); i++) {
                ChunkUploadReqVO req = ChunkUploadReqVO.builder()
                        .fileMd5(claimedMd5).chunkNumber(i).totalChunks(pieces.size())
                        .fileSize((long) content.length).chunkSize((long) chunkSize)
                        .fileName("校验失败.md").build();
                service.uploadChunk(req, new MockMultipartFile("file", "chunk",
                        "application/octet-stream", pieces.get(i)));
            }
            upload.commit();
            createdSessionIds.addAll(sessionIdsByMd5(upload, claimedMd5));

            // ── 合并:外层事务 + 一个「独立事务」 ──────────────────────
            // ⚠️ 这里手工搭出生产的两个要素:
            //    ① 外层是一个**真事务**(连接关掉 autoCommit),最后回滚 ——
            //       生产里是异常抛出去之后 Spring 回滚;
            //    ② 「标记失败」走的是**另一条连接**(生产里是 REQUIRES_NEW)。
            //    少了 ②,失败记录会被外层回滚一起带走 —— 会话永远停在「上传中」,
            //    一直占着唯一索引的坑位,这份文件再也传不上去。
            //
            // ⚠️ 为什么不用 factory.openSession() 直接开:那个会话是 autoCommit=true
            //    (MyBatis 用的是 SpringManagedTransaction,提交/回滚都归 Spring 管,
            //    它自己一个都不碰)—— 那样每条语句当场就提交了,压根没有「回滚」这回事,
            //    测出来永远是「通过」,什么也证明不了。
            //    这里用一个「会话自己管事务」的工厂:会话的 commit()/rollback() 真的生效。
            SqlSessionFactory transactional = MybatisTestSupport.transactionalSessionFactory();
            try (SqlSession outer = transactional.openSession();
                 SqlSession inner = transactional.openSession()) {

                CustomerService merging = new CustomerServiceImpl(
                        outer.getMapper(AiCustomerServiceMdStorageMapper.class),
                        outer.getMapper(AiCustomerServiceFileStorageMapper.class),
                        outer.getMapper(FileChunkInfoMapper.class),
                        outer.getMapper(CustomerServiceFileListMapper.class),
                        new FileChunkStore(properties()),
                        new MarkdownFileStore(properties()),
                        VectorStoreTestSupport.vectorStore(new StubEmbeddingClient(1024)),
                        // ES 用桩:单测不许碰真的 ES
                        new StubEsChunkService(),
                        event -> {
                        },
                        // ⚠️ 独立事务:走另一条连接(会话),提交后不受外层回滚影响
                        new FileUploadTxService(
                                inner.getMapper(AiCustomerServiceFileStorageMapper.class)),
                        // ⚠️ 知识库:请求里没带知识库 ID 时,文件落到「默认知识库」名下
                        new KnowledgeBaseService(outer.getMapper(AiCsKnowledgeBaseMapper.class)),
                        properties());

                MergeFileReqVO req = MergeFileReqVO.builder().fileMd5(claimedMd5).build();
                BizException e = assertThrows(BizException.class, () -> merging.mergeFile(req));
                assertEquals(ResponseCodeEnum.CHUNK_CHECKSUM_MISMATCH.getErrorCode(), e.getErrorCode());

                // 独立事务提交(生产里是 REQUIRES_NEW 自己提交)
                inner.commit();
                // 外层事务回滚(生产里是异常抛出去之后 Spring 回滚)
                outer.rollback();
            }

            // 失败记录还在(没被外层回滚带走)
            // ⚠️ 用一个**新会话**来查:MyBatis 开着一级缓存,同一个 SqlSession 里
            //    「参数完全相同」的第二次查询会直接返回缓存里的旧结果(SQL 根本不执行)。
            try (SqlSession verify = factory.openSession()) {
                AiCustomerServiceFileStorageDO after = verify.getMapper(AiCustomerServiceFileStorageMapper.class)
                        .selectListByMd5(claimedMd5).stream().findFirst().orElse(null);
                assertNotNull(after, "会话行不该消失");
                assertEquals(AiCustomerServiceFileStatusEnum.FAILED.getCode(), after.getStatus(),
                        "⚠️ 失败标记必须留下 —— 被回滚掉的话,会话会一直占着唯一索引的坑位,"
                                + "这份文件再也传不上去");
                assertNotNull(after.getErrorMsg(), "失败原因也要留下,前端才知道发生了什么");
            }
        }
    }

    @Test
    @DisplayName("分片落盘 → 先写临时文件再原子改名,不留半截文件、不留临时文件")
    void chunkIsWrittenAtomically() throws Exception {
        byte[] content = content("原子写");
        String md5 = md5(content);
        try (SqlSession session = factory.openSession()) {
            CustomerService service = service(session);
            ChunkUploadRspVO rsp = uploadChunk(service, md5, content, 0, 1, content.length, "原子写.md");
            session.commit();
            createdSessionIds.addAll(sessionIdsByMd5(session, md5));

            Path chunkDir = tempDir.resolve("chunks").resolve(rsp.getUploadId());
            Path part = chunkDir.resolve("0.part");
            assertTrue(Files.isRegularFile(part), "分片文件应该在");
            // 内容完整(不是写了一半的)
            assertArrayEquals(content, Files.readAllBytes(part), "分片内容必须完整");

            // ⚠️ 临时文件不能留在目录里 —— 它是个没人认领的半截文件
            try (var files = Files.list(chunkDir)) {
                List<String> names = files.map(p -> p.getFileName().toString()).toList();
                assertTrue(names.stream().noneMatch(n -> n.endsWith(".tmp")),
                        "不该留下临时文件:" + names);
            }

            // ── 同一片重传(内容不一样)→ 原子替换,不能拼成「一半旧一半新」 ──
            byte[] replacement = "换了个内容,长度也不一样".getBytes(StandardCharsets.UTF_8);
            ChunkUploadReqVO req = ChunkUploadReqVO.builder()
                    .fileMd5(md5).chunkNumber(0).totalChunks(1)
                    .fileSize((long) content.length).chunkSize((long) content.length)
                    .fileName("原子写.md").build();
            service.uploadChunk(req, new MockMultipartFile("file", "chunk",
                    "application/octet-stream", replacement));
            session.commit();

            assertArrayEquals(replacement, Files.readAllBytes(part),
                    "重传之后文件里应该是新内容(原子替换,不是追加、也不是新旧混在一起)");
            try (var files = Files.list(chunkDir)) {
                List<String> names = files.map(p -> p.getFileName().toString()).toList();
                assertTrue(names.stream().noneMatch(n -> n.endsWith(".tmp")),
                        "不该留下临时文件:" + names);
            }
        }
    }

    // ────────────────────────────────────────────────────────────────
    // 下面这几个用例盯的是「列表里看得见上传中的会话」这件事 ——
    // 传到一半被中断的大文件,用户得能在列表里看见它、并且能把它删掉
    // (删掉才能把坑位让出来、把磁盘上的碎片清干净)。
    // ────────────────────────────────────────────────────────────────

    @Test
    @DisplayName("传到一半的上传 → 列表里有一行「上传中」,删掉它会把分片一起清干净")
    void interruptedUploadIsListedAndCanBeDeleted() throws Exception {
        byte[] content = content("传到一半");
        String md5 = md5(content);
        int chunkSize = 64;
        int total = split(content, chunkSize).size();

        try (SqlSession session = factory.openSession()) {
            CustomerService service = service(session);
            uploadChunk(service, md5, content, 0, total, chunkSize, "传到一半.md");
            session.commit();
            createdSessionIds.addAll(sessionIdsByMd5(session, md5));

            // ── 列表里要看得见它 ───────────────────────────────────
            MdFileListReqVO listReq = new MdFileListReqVO();
            listReq.setSize(100);
            List<MdFileVO> rows = service.listFiles(listReq).getData();
            MdFileVO uploadRow = rows.stream()
                    .filter(r -> "upload".equals(r.getRecordType()))
                    .findFirst()
                    .orElseThrow(() -> new AssertionError("⚠️ 列表里应该有「上传中」的那一行 —— "
                            + "看不见的话,用户根本不知道有个上传卡在那儿"));
            assertEquals(FileListStatusEnum.UPLOADING.getCode(), uploadRow.getStatus());
            assertEquals("上传中", uploadRow.getStatusDesc());
            assertEquals("传到一半.md", uploadRow.getOriginalFileName());
            assertEquals(1, uploadRow.getUploadedChunks());
            assertEquals(total, uploadRow.getTotalChunks());
            assertNotNull(uploadRow.getUploadId(), "上传会话那行要带 upload_id(分片目录名)");

            // 分片确实在磁盘上(下面要确认它被清掉了)
            Path chunkDir = tempDir.resolve("chunks").resolve(uploadRow.getUploadId());
            assertTrue(Files.isDirectory(chunkDir), "分片目录应该在那儿");

            // ── 删掉它 ─────────────────────────────────────────────
            UploadDeleteReqVO del = new UploadDeleteReqVO();
            del.setId(uploadRow.getId());
            assertEquals(Boolean.TRUE, service.deleteUpload(del).getData());
            session.commit();

            // 会话行没了 —— 它占着唯一索引的坑位,不走的话同一份文件再也传不上去
            assertTrue(session.getMapper(AiCustomerServiceFileStorageMapper.class)
                            .selectListByMd5(md5).isEmpty(),
                    "会话行该没了 —— 不删的话它会一直占着 uk_file_storage_active_md5 的坑位");
            // 分片记录没了
            assertEquals(0L, session.getMapper(FileChunkInfoMapper.class)
                    .countByFileId(uploadRow.getId()), "分片记录该清干净");
            // 磁盘上的分片目录也没了
            assertFalse(Files.exists(chunkDir), "磁盘上的分片目录该被删掉 —— 不删就一直占地方");
        }
    }

    @Test
    @DisplayName("合并完之后 → 列表里只有一行(知识库文件),会话不单独列一行")
    void mergedUploadIsNotListedTwice() {
        byte[] content = content("合并后");
        String md5 = md5(content);
        int chunkSize = 64;
        List<byte[]> pieces = split(content, chunkSize);

        try (SqlSession session = factory.openSession()) {
            CustomerService service = service(session);
            for (int i = 0; i < pieces.size(); i++) {
                uploadChunk(service, md5, content, i, pieces.size(), chunkSize, "合并后.md");
            }
            session.commit();
            MergeFileRspVO merged = service.mergeFile(
                    MergeFileReqVO.builder().fileMd5(md5).build()).getData();
            session.commit();
            createdMdIds.add(merged.getMdStorageId());
            createdSessionIds.addAll(sessionIdsByMd5(session, md5));

            MdFileListReqVO listReq = new MdFileListReqVO();
            listReq.setSize(100);
            List<MdFileVO> rows = service.listFiles(listReq).getData();
            long sameFile = rows.stream()
                    .filter(r -> "合并后.md".equals(r.getOriginalFileName()))
                    .count();
            assertEquals(1, sameFile, "⚠️ 同一个文件不该出现两行(合并后的会话由知识库文件那行代表)");
            MdFileVO row = rows.stream()
                    .filter(r -> "合并后.md".equals(r.getOriginalFileName()))
                    .findFirst().orElseThrow();
            assertEquals("file", row.getRecordType());
            assertEquals(FileListStatusEnum.PENDING.getCode(), row.getStatus());
            assertEquals("待处理", row.getStatusDesc());
        }
    }

    @Test
    @DisplayName("按状态筛选 → 「上传中」筛出上传会话,「待处理」筛出知识库文件(两套码不打架)")
    void listStatusFilterUsesUnifiedCodes() {
        byte[] content = content("筛选");
        String md5 = md5(content);
        int chunkSize = 64;
        int total = split(content, chunkSize).size();

        try (SqlSession session = factory.openSession()) {
            CustomerService service = service(session);
            // 一个传到一半的会话
            uploadChunk(service, md5, content, 0, total, chunkSize, "筛选.md");
            session.commit();
            createdSessionIds.addAll(sessionIdsByMd5(session, md5));

            // ── 筛「上传中」→ 只有那一条会话 ───────────────────────
            MdFileListReqVO uploading = new MdFileListReqVO();
            uploading.setSize(100);
            uploading.setStatus(FileListStatusEnum.UPLOADING.getCode());
            List<MdFileVO> uploadingRows = service.listFiles(uploading).getData();
            assertTrue(uploadingRows.stream().allMatch(r -> "upload".equals(r.getRecordType())),
                    "筛「上传中」不该混进知识库文件");
            assertTrue(uploadingRows.stream().anyMatch(r -> "筛选.md".equals(r.getOriginalFileName())),
                    "刚传的那一半应该在结果里");

            // ── 筛「待处理」→ 只有知识库文件,会话不在这儿 ──────────
            MdFileListReqVO pending = new MdFileListReqVO();
            pending.setSize(100);
            pending.setStatus(FileListStatusEnum.PENDING.getCode());
            List<MdFileVO> pendingRows = service.listFiles(pending).getData();
            assertTrue(pendingRows.stream().allMatch(r -> "file".equals(r.getRecordType())),
                    "筛「待处理」不该混进上传会话 —— 两张表的状态码不是一回事,换算错了就会串");
        }
    }

    @Test
    @DisplayName("删掉知识库文件 → 这次上传留下的会话也跟着清掉(不留指向已删文件的记录)")
    void deletingFileRemovesItsUploadSession() {
        byte[] content = content("连坐");
        String md5 = md5(content);
        int chunkSize = 64;
        List<byte[]> pieces = split(content, chunkSize);

        try (SqlSession session = factory.openSession()) {
            CustomerService service = service(session);
            for (int i = 0; i < pieces.size(); i++) {
                uploadChunk(service, md5, content, i, pieces.size(), chunkSize, "连坐.md");
            }
            session.commit();
            MergeFileRspVO merged = service.mergeFile(
                    MergeFileReqVO.builder().fileMd5(md5).build()).getData();
            session.commit();
            createdMdIds.add(merged.getMdStorageId());
            createdSessionIds.addAll(sessionIdsByMd5(session, md5));

            // 合并完了,会话还在(它记着「这份文件是这次上传合并出来的」)
            assertFalse(session.getMapper(AiCustomerServiceFileStorageMapper.class)
                    .selectListByMd5(md5).isEmpty(), "合并之后会话行应该还在");

            // ⚠️ 只有「已完成」「失败」的文件能删 —— 先把状态改成「已完成」
            session.getMapper(AiCustomerServiceMdStorageMapper.class).markCompleted(
                    merged.getMdStorageId(), AiCustomerServiceMdStorageMapper.STATUS_COMPLETED, 1, 1, "stub-model");
            session.commit();

            MdDeleteReqVO del = new MdDeleteReqVO();
            del.setId(merged.getMdStorageId());
            assertEquals(Boolean.TRUE, service.deleteFile(del).getData());
            session.commit();

            assertNull(session.getMapper(AiCustomerServiceMdStorageMapper.class)
                    .selectById(merged.getMdStorageId()), "知识库文件该没了");
            assertTrue(session.getMapper(AiCustomerServiceFileStorageMapper.class)
                            .selectListByMd5(md5).isEmpty(),
                    "⚠️ 会话行也该清掉 —— 留着就是一条「指向已删文件」的孤儿记录");
        }
    }

    @Test
    @DisplayName("已经合并进知识库的会话 → 不许按「删上传」删(得删知识库文件)")
    void mergedSessionCannotBeDeletedAsUpload() {
        byte[] content = content("已合并");
        String md5 = md5(content);
        int chunkSize = 64;
        List<byte[]> pieces = split(content, chunkSize);

        try (SqlSession session = factory.openSession()) {
            CustomerService service = service(session);
            for (int i = 0; i < pieces.size(); i++) {
                uploadChunk(service, md5, content, i, pieces.size(), chunkSize, "已合并.md");
            }
            session.commit();
            MergeFileRspVO merged = service.mergeFile(
                    MergeFileReqVO.builder().fileMd5(md5).build()).getData();
            session.commit();
            createdMdIds.add(merged.getMdStorageId());
            createdSessionIds.addAll(sessionIdsByMd5(session, md5));

            Long sessionId = sessionIdsByMd5(session, md5).get(0);
            UploadDeleteReqVO del = new UploadDeleteReqVO();
            del.setId(sessionId);
            BizException e = assertThrows(BizException.class, () -> service.deleteUpload(del));
            assertEquals(ResponseCodeEnum.UPLOAD_ALREADY_MERGED.getErrorCode(), e.getErrorCode());
            session.commit();

            // ⚠️ 知识库文件还在(没被误删)
            assertNotNull(session.getMapper(AiCustomerServiceMdStorageMapper.class)
                    .selectById(merged.getMdStorageId()), "知识库文件不该被删");
        }
    }
}
