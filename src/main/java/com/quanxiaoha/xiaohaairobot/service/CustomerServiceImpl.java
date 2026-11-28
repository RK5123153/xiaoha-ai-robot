package com.quanxiaoha.xiaohaairobot.service;

import cn.hutool.core.io.FileUtil;
import cn.hutool.core.util.StrUtil;
import com.quanxiaoha.xiaohaairobot.config.CustomerServiceProperties;
import com.quanxiaoha.xiaohaairobot.domain.dos.AiCustomerServiceFileStorageDO;
import com.quanxiaoha.xiaohaairobot.domain.dos.AiCustomerServiceMdStorageDO;
import com.quanxiaoha.xiaohaairobot.domain.dos.FileChunkInfoDO;
import com.quanxiaoha.xiaohaairobot.domain.mapper.AiCustomerServiceFileStorageMapper;
import com.quanxiaoha.xiaohaairobot.domain.mapper.AiCustomerServiceMdStorageMapper;
import com.quanxiaoha.xiaohaairobot.domain.mapper.FileChunkInfoMapper;
import com.quanxiaoha.xiaohaairobot.enums.AiCustomerServiceFileStatusEnum;
import com.quanxiaoha.xiaohaairobot.enums.AiCustomerServiceMdStatusEnum;
import com.quanxiaoha.xiaohaairobot.enums.ResponseCodeEnum;
import com.quanxiaoha.xiaohaairobot.event.AiCustomerServiceMdUploadedEvent;
import com.quanxiaoha.xiaohaairobot.exception.BizException;
import com.quanxiaoha.xiaohaairobot.model.vo.customer.CheckFileReqVO;
import com.quanxiaoha.xiaohaairobot.model.vo.customer.CheckFileRspVO;
import com.quanxiaoha.xiaohaairobot.model.vo.customer.ChunkUploadReqVO;
import com.quanxiaoha.xiaohaairobot.model.vo.customer.ChunkUploadRspVO;
import com.quanxiaoha.xiaohaairobot.model.vo.customer.MdDeleteReqVO;
import com.quanxiaoha.xiaohaairobot.model.vo.customer.MdFileListReqVO;
import com.quanxiaoha.xiaohaairobot.model.vo.customer.MdFileVO;
import com.quanxiaoha.xiaohaairobot.model.vo.customer.MdRemarkReqVO;
import com.quanxiaoha.xiaohaairobot.model.vo.customer.MdUploadRspVO;
import com.quanxiaoha.xiaohaairobot.model.vo.customer.MergeFileReqVO;
import com.quanxiaoha.xiaohaairobot.model.vo.customer.MergeFileRspVO;
import com.quanxiaoha.xiaohaairobot.support.FileChunkStore;
import com.quanxiaoha.xiaohaairobot.support.MarkdownFileStore;
import com.quanxiaoha.xiaohaairobot.utils.PageResponse;
import com.quanxiaoha.xiaohaairobot.utils.Response;
import lombok.extern.slf4j.Slf4j;
import org.springframework.ai.vectorstore.VectorStore;
import org.springframework.ai.vectorstore.filter.FilterExpressionBuilder;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.web.multipart.MultipartFile;

import java.io.IOException;
import java.nio.file.Path;
import java.time.Instant;
import java.time.LocalDate;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.UUID;
import java.util.regex.Pattern;

/**
 * AI 智能客服业务实现 —— Markdown 问答文件的上传。
 *
 * <p>处理链路:校验 → 落盘(顺带算 hash、判二进制)→ 判重 → 入库 → 发布「上传完成」事件。
 *
 * <p>⚠️ <b>落盘和入库之间有回滚</b>:入库失败要把刚写的文件删掉,反之亦然。
 * 两边对不上(有文件没记录 / 有记录没文件)都是「谁也管不着」的孤儿数据 ——
 * 前者会在磁盘上越攒越多,后者会让向量化线程拿着一个不存在的文件去干活。
 */
@Service
@Slf4j
public class CustomerServiceImpl implements CustomerService {

    /** 允许的扩展名(小写,不含点)—— 只认 Markdown */
    private static final String MARKDOWN_EXTENSION = "md";

    /**
     * MD5 的格式 —— 32 位十六进制。
     *
     * <p>⚠️ 数据库里这一列是 {@code varchar(32)},传个 64 位的长串(SHA-256)进去会直接抛数据库错误
     * —— 一个坏请求变成 500。在入口处挡住,前端拿到的是一句「MD5 格式不对」。
     */
    private static final Pattern MD5_PATTERN = Pattern.compile("^[0-9a-f]{32}$");

    /** 问答文件 Mapper */
    private final AiCustomerServiceMdStorageMapper mapper;

    /** 文件上传会话 Mapper —— 分片上传(秒传/断点续传)那套 */
    private final AiCustomerServiceFileStorageMapper fileStorageMapper;

    /** 分片信息 Mapper —— 断点续传靠它回答「哪几片已经传过了」 */
    private final FileChunkInfoMapper chunkInfoMapper;

    /** 分片落盘仓库 */
    private final FileChunkStore chunkStore;

    /** 文件落盘仓库 */
    private final MarkdownFileStore fileStore;

    /** 向量库 —— 删文件时要把这个文件的向量一并清掉 */
    private final VectorStore vectorStore;

    /** 事件发布器 —— 上传完成后把「文件已入库」这个事实发出去 */
    private final ApplicationEventPublisher eventPublisher;

    /** 单文件大小上限(字节) */
    private final long maxFileSize;

    /** 上传会话的有效期(小时)—— 每次传片都往后推 */
    private final int chunkExpireHours;

    public CustomerServiceImpl(AiCustomerServiceMdStorageMapper mapper,
                               AiCustomerServiceFileStorageMapper fileStorageMapper,
                               FileChunkInfoMapper chunkInfoMapper,
                               FileChunkStore chunkStore,
                               MarkdownFileStore fileStore,
                               VectorStore vectorStore,
                               ApplicationEventPublisher eventPublisher,
                               CustomerServiceProperties properties) {
        this.mapper = mapper;
        this.fileStorageMapper = fileStorageMapper;
        this.chunkInfoMapper = chunkInfoMapper;
        this.chunkStore = chunkStore;
        this.fileStore = fileStore;
        this.vectorStore = vectorStore;
        this.eventPublisher = eventPublisher;
        this.maxFileSize = properties.getMaxFileSize();
        this.chunkExpireHours = properties.getChunkExpireHours();
    }

    @Override
    public Response<MdUploadRspVO> uploadMarkdownFile(MultipartFile file) {
        // ── 1. 校验 ──────────────────────────────────────────────
        if (file == null || file.isEmpty()) {
            throw new BizException(ResponseCodeEnum.UPLOAD_FILE_EMPTY);
        }
        // 原始文件名:去掉首尾空白;空的话当「没传文件」
        String originalFileName = StrUtil.trim(file.getOriginalFilename());
        if (StrUtil.isBlank(originalFileName)) {
            throw new BizException(ResponseCodeEnum.UPLOAD_FILE_EMPTY);
        }
        if (!isMarkdown(originalFileName)) {
            throw new BizException(ResponseCodeEnum.ONLY_SUPPORT_MARKDOWN);
        }
        long fileSize = file.getSize();
        if (fileSize > maxFileSize) {
            throw new BizException(ResponseCodeEnum.UPLOAD_FILE_TOO_LARGE);
        }

        // ── 2. 落盘(一次读盘:算 SHA-256 + 判二进制 + 写文件)────────
        MarkdownFileStore.StoredMarkdown stored;
        try {
            stored = fileStore.store(file);
        } catch (IOException e) {
            log.error("[customer-service] Markdown 文件落盘失败:{}", originalFileName, e);
            throw new BizException(ResponseCodeEnum.UPLOAD_FILE_FAILED);
        }

        // ⚠️ 内容不是文本(把二进制改了个 .md 后缀传上来的)—— 刚写的文件得删掉,
        //    不然知识库目录里躺着一个谁也用不了的二进制文件。
        if (!stored.textLike()) {
            fileStore.delete(stored.relativePath());
            throw new BizException(ResponseCodeEnum.MD_FILE_NOT_TEXT);
        }

        // ── 3. 判重(按内容 hash,不是按文件名)────────────────────
        //    ⚠️ 判重放在落盘之后:为了算 hash 得先把内容过一遍,而 MultipartFile 的流
        //    读两遍不一定都安全(取决于容器怎么存临时文件)。先落盘再查库,
        //    只用一遍流,代价是重复上传会白写一次文件 —— 重复是少数情况,这个取舍划算。
        AiCustomerServiceMdStorageDO duplicated = mapper.selectByFileHash(stored.sha256());
        if (duplicated != null) {
            fileStore.delete(stored.relativePath());
            log.warn("[customer-service] Markdown 文件重复上传,已拒:{} (已有记录 id={})",
                    originalFileName, duplicated.getId());
            throw new BizException(ResponseCodeEnum.MD_FILE_DUPLICATED);
        }

        // ── 4. 入库 ──────────────────────────────────────────────
        //    ⚠️ create_time / update_time 不填:表上有 DEFAULT CURRENT_TIMESTAMP,
        //    update_time 还有触发器自动维护。自己填反而可能填错(时区、精度)。
        AiCustomerServiceMdStorageDO record = AiCustomerServiceMdStorageDO.builder()
                .originalFileName(originalFileName)
                .newFileName(stored.newFileName())
                // 存相对路径:根目录配在 yml 里,换机器只要改配置
                .filePath(stored.relativePath())
                .fileSize(stored.size())
                .fileHash(stored.sha256())
                // ⚠️ MD5 顺手记下来:以后有人用分片上传传同一份内容时,
                //    「文件检查」接口能认出「这内容已经传过了」→ 秒传,不用再传一遍。
                .fileMd5(stored.md5())
                // 只到「待处理」为止 —— 切分和向量化是异步线程的活
                .status(AiCustomerServiceMdStatusEnum.PENDING.getCode())
                // 所属知识库留 null = 默认知识库(表上 kb_id 可空,FK 是 ON DELETE SET NULL)
                .kbId(null)
                // 上传人留 null:本项目还没接鉴权
                .userId(null)
                .deleted(false)
                .build();
        try {
            mapper.insert(record);
        } catch (RuntimeException e) {
            // ⚠️ 入库失败 → 把刚写的文件删掉,别留孤儿文件
            fileStore.delete(stored.relativePath());
            log.error("[customer-service] Markdown 文件入库失败:{}", originalFileName, e);
            throw new BizException(ResponseCodeEnum.UPLOAD_FILE_FAILED);
        }

        log.info("[customer-service] Markdown 问答文件上传成功:{} -> {} ({} 字节, id={})",
                originalFileName, stored.relativePath(), stored.size(), record.getId());

        // ── 5. 发布「上传完成」事件 ──────────────────────────────
        //    ⚠️ 上传接口只负责「报告事实」,不负责「处理」:
        //    向量化由订阅方在自己的线程上做(见 AiCustomerServiceMdUploadedListener),
        //    上传请求不会被调 embedding 接口的耗时拖住。
        publishUploadedEvent(record);

        return Response.success(MdUploadRspVO.of(record));
    }

    /**
     * 发布「文件上传完成」事件。
     *
     * <p>⚠️ <b>发事件失败不能让上传失败</b>:文件已经落盘入库了(状态「待处理」),
     * 用户该拿到的响应一个都不能少。事件只是<b>快车道</b>——
     * 真丢了,轮询线程下一轮也会把这份文件领走(见 {@code MdVectorizeService#poll})。
     *
     * @param record 刚落库的记录
     */
    private void publishUploadedEvent(AiCustomerServiceMdStorageDO record) {
        try {
            eventPublisher.publishEvent(new AiCustomerServiceMdUploadedEvent(
                    record.getId(), record.getFilePath(), record.getOriginalFileName()));
        } catch (RuntimeException e) {
            log.warn("[customer-service] 发布上传事件失败(id={}),上传本身不受影响,交给轮询兜底:{}",
                    record.getId(), e.getMessage());
        }
    }

    @Override
    public Response<CheckFileRspVO> checkFile(CheckFileReqVO req) {
        String fileMd5 = normalizeMd5(req.getFileMd5());
        Long kbId = req.getKbId();

        // ── ① 内容已经在知识库里 → 秒传 ──────────────────────────
        //    判据是「这个内容有没有入库」,和整文件上传那边的 SHA-256 判重是同一个口径:
        //    同一份内容在库里已经有了,再传一遍就是重复。
        AiCustomerServiceMdStorageDO known = mapper.selectByMd5(fileMd5);
        if (known != null) {
            log.info("[customer-service] 文件检查 md5={} → 秒传(知识库里已有 id={})", fileMd5, known.getId());
            return Response.success(CheckFileRspVO.builder()
                    .exists(true)
                    .needUpload(false)
                    // ⚠️ 永远是列表,不会是 null:前端直接遍历就行,不用判空
                    .uploadedChunks(List.of())
                    .build());
        }

        // ── ② 没有入库记录 → 看有没有正在进行的上传会话 ──────────
        //    找的是「活跃」会话(上传中 / 待处理),按 (MD5, 知识库) 精确对上。
        AiCustomerServiceFileStorageDO session = fileStorageMapper.selectActiveByMd5(fileMd5, kbId);
        if (session == null) {
            // 什么都没有:前端从头传
            log.info("[customer-service] 文件检查 md5={} kbId={} → 全新上传", fileMd5, kbId);
            return Response.success(CheckFileRspVO.builder()
                    .exists(false)
                    .needUpload(true)
                    .uploadedChunks(List.of())
                    .build());
        }

        // ⚠️ 会话已经合并登记进知识库了(md_storage_id 有值)→ 内容在库里 → 秒传。
        //    这一步是兜底:万一合并时没把 MD5 写进知识库文件表,上面 ① 就认不出来。
        if (session.getMdStorageId() != null) {
            log.info("[customer-service] 文件检查 md5={} → 秒传(会话已合并,mdStorageId={})",
                    fileMd5, session.getMdStorageId());
            return Response.success(CheckFileRspVO.builder()
                    .exists(true)
                    .needUpload(false)
                    .uploadedChunks(List.of())
                    .build());
        }

        // ── ③ 断点续传:把已经传好的分片序号告诉前端 ──────────────
        List<Integer> uploaded = chunkInfoMapper.selectChunkNumbers(session.getId());
        int total = (session.getTotalChunks() != null) ? session.getTotalChunks() : 0;
        // ⚠️ needUpload 的语义是「还有片没传」,不是「这个文件在不在」:
        //    分片都齐了(只差合并)时,前端不用再传任何一片,直接去调合并接口。
        boolean allUploaded = total > 0 && uploaded.size() >= total;
        log.info("[customer-service] 文件检查 md5={} kbId={} → 断点续传(已传 {}/{} 片)",
                fileMd5, kbId, uploaded.size(), total);
        return Response.success(CheckFileRspVO.builder()
                .exists(true)
                .needUpload(!allUploaded)
                .uploadedChunks(uploaded)
                .totalChunks(total)
                .uploadId(session.getUploadId())
                .build());
    }

    @Override
    @Transactional(rollbackFor = Exception.class)
    public Response<ChunkUploadRspVO> uploadChunk(ChunkUploadReqVO req, MultipartFile file) {
        // ── 1. 校验 ──────────────────────────────────────────────
        if (file == null || file.isEmpty()) {
            throw new BizException(ResponseCodeEnum.UPLOAD_FILE_EMPTY);
        }
        String fileMd5 = normalizeMd5(req.getFileMd5());
        int chunkNumber = requireChunkNumber(req.getChunkNumber());
        int totalChunks = requirePositive(req.getTotalChunks(), "总分片数");
        long fileSize = requirePositive(req.getFileSize(), "文件大小");
        long chunkSize = requirePositive(req.getChunkSize(), "分片大小");
        // ⚠️ 分片序号必须落在 [0, 总片数) 里:越界说明前端算错了或者参数被改了,
        //    这种片拼进去就是一份坏文件。
        if (chunkNumber >= totalChunks) {
            throw new BizException(ResponseCodeEnum.CHUNK_PARAM_INVALID);
        }
        // ⚠️ 单片也不能超过整个文件的上限:分片传的是任意二进制,别让它变成绕过大文件限制的后门。
        if (file.getSize() > maxFileSize) {
            throw new BizException(ResponseCodeEnum.UPLOAD_FILE_TOO_LARGE);
        }
        String fileName = StrUtil.trimToNull(req.getFileName());
        if (fileName == null) {
            throw new BizException(ResponseCodeEnum.CHUNK_PARAM_INVALID);
        }
        if (!isMarkdown(fileName)) {
            throw new BizException(ResponseCodeEnum.ONLY_SUPPORT_MARKDOWN);
        }
        Long kbId = req.getKbId();

        // ── 2. 找 / 建上传会话 ──────────────────────────────────
        AiCustomerServiceFileStorageDO session = fileStorageMapper.selectActiveByMd5(fileMd5, kbId);
        if (session == null) {
            session = createSession(fileMd5, fileName, fileSize, chunkSize, totalChunks, kbId);
        } else if (!Objects.equals(session.getTotalChunks(), totalChunks)
                || !Objects.equals(session.getFileSize(), fileSize)) {
            // ⚠️ 同一个会话里的「总片数 / 文件大小」必须前后一致 —— 前端换了切片大小还接着传,
            //    拼出来的是一份对不上的文件(大小可能刚好一样,内容是乱的)。
            throw new BizException(ResponseCodeEnum.CHUNK_CONFLICT);
        }

        // ── 3. 分片落盘 ──────────────────────────────────────────
        FileChunkStore.StoredChunk stored;
        try {
            stored = chunkStore.store(session.getUploadId(), chunkNumber, file);
        } catch (IOException e) {
            log.error("[customer-service] 分片落盘失败:md5={} 第 {} 片", fileMd5, chunkNumber, e);
            throw new BizException(ResponseCodeEnum.UPLOAD_FILE_FAILED);
        }

        // ── 4. 记这一片 ──────────────────────────────────────────
        try {
            chunkInfoMapper.upsertChunk(session.getId(), session.getUploadId(), fileMd5,
                    chunkNumber, stored.relativePath(), stored.size(), stored.md5());
        } catch (RuntimeException e) {
            // ⚠️ 入库失败 → 把刚落的分片删掉,别留孤儿文件(磁盘上有个谁也管不着的碎片)
            chunkStore.delete(stored.relativePath());
            log.error("[customer-service] 分片入库失败:md5={} 第 {} 片", fileMd5, chunkNumber, e);
            throw new BizException(ResponseCodeEnum.UPLOAD_FILE_FAILED);
        }

        // ⚠️ 事务回滚了(提交失败、或者别的地方抛异常)→ 会话行没了,这片也就没人认领了。
        //    在这儿挂个「回滚钩子」,回滚时顺手把文件删掉 —— 不用等清理任务来扫。
        registerRollbackCleanup(stored.relativePath());

        // ── 5. 刷新进度 + 给会话续命 ─────────────────────────────
        //    ⚠️ 计数按分片表里实际有几片算(不是自己 +1):分片是并行传的,
        //    自己 +1 在并发下永远追不上真实进度。
        fileStorageMapper.refreshUploadedChunks(session.getId());
        fileStorageMapper.extendExpire(session.getId(), chunkExpireHours);
        long uploaded = chunkInfoMapper.countByFileId(session.getId());
        log.info("[customer-service] 分片上传:md5={} 第 {}/{} 片(共传了 {} 片)",
                fileMd5, chunkNumber, totalChunks, uploaded);

        return Response.success(ChunkUploadRspVO.builder()
                .uploadId(session.getUploadId())
                .chunkNumber(chunkNumber)
                .uploadedChunks((int) uploaded)
                .totalChunks(totalChunks)
                .build());
    }

    /**
     * 建一条上传会话 —— 第一次传某片时用。
     *
     * <p>⚠️ <b>并发下可能撞唯一索引</b>:两个分片同时到达,都发现「没有会话」,都去建 ——
     * 唯一索引 {@code uk_file_storage_active_md5}(同一 (内容, 知识库) 只允许一条活跃会话)
     * 会挡住其中一个。这里不靠识别异常类型(不同环境下抛的异常不一样:
     * Spring 事务里是 {@code DuplicateKeyException},裸 MyBatis 里是 {@code PersistenceException}),
     * 而是<b>重查一次</b>:查到了就是别人建好了,接着用;查不到说明是真的插入失败,把原异常抛出去。
     *
     * @return 新的(或刚被别人建好的)会话
     */
    private AiCustomerServiceFileStorageDO createSession(String fileMd5, String fileName, long fileSize,
                                                         long chunkSize, int totalChunks, Long kbId) {
        AiCustomerServiceFileStorageDO record = AiCustomerServiceFileStorageDO.builder()
                // ⚠️ 会话 ID 是服务端生成的 UUID —— 磁盘上的分片目录名就是它。
                //    不用用户输入(MD5 / 文件名)拼路径:那些是用户可控的,拼进去就是路径穿越漏洞。
                .uploadId(UUID.randomUUID().toString())
                .fileName(fileName)
                .fileMd5(fileMd5)
                .fileExt(FileUtil.extName(fileName))
                .fileSize(fileSize)
                .chunkSize(chunkSize)
                .totalChunks(totalChunks)
                .uploadedChunks(0)
                .status(AiCustomerServiceFileStatusEnum.UPLOADING.getCode())
                .kbId(kbId)
                .userId(null)
                .deleted(false)
                // ⚠️ expire_time 有数据库默认值(创建时间 + 24 小时),但那和配置的
                //    chunk-expire-hours 没关系 —— 这里显式写,配置才真的生效。
                .expireTime(Instant.now().plus(chunkExpireHours, ChronoUnit.HOURS))
                .build();
        try {
            fileStorageMapper.insert(record);
            return record;
        } catch (RuntimeException e) {
            AiCustomerServiceFileStorageDO existing = fileStorageMapper.selectActiveByMd5(fileMd5, kbId);
            if (existing == null) {
                throw e;
            }
            log.info("[customer-service] 上传会话被别人抢先建了(md5={}),接着用这条", fileMd5);
            return existing;
        }
    }

    @Override
    @Transactional(rollbackFor = Exception.class)
    public Response<MergeFileRspVO> mergeFile(MergeFileReqVO req) {
        String fileMd5 = normalizeMd5(req.getFileMd5());
        Long kbId = req.getKbId();

        // ── 1. 找会话 ────────────────────────────────────────────
        AiCustomerServiceFileStorageDO session = fileStorageMapper.selectActiveByMd5(fileMd5, kbId);
        if (session == null) {
            // ⚠️ 幂等:可能已经合并过了 —— 合并成功后会话就推进到「已完成」,不再是活跃会话。
            AiCustomerServiceMdStorageDO known = mapper.selectByMd5(fileMd5);
            if (known != null) {
                log.info("[customer-service] 合并请求:md5={} 已经合并过了,直接返回(id={})", fileMd5, known.getId());
                return Response.success(mergeResult(known, true));
            }
            throw new BizException(ResponseCodeEnum.CHUNK_SESSION_NOT_FOUND);
        }
        // ⚠️ 幂等:会话上已经挂着知识库文件 ID —— 合并过了,直接返回那次的结果
        if (session.getMdStorageId() != null) {
            AiCustomerServiceMdStorageDO known = mapper.selectById(session.getMdStorageId());
            if (known != null) {
                log.info("[customer-service] 合并请求:md5={} 这个会话已经合并过(id={})", fileMd5, known.getId());
                return Response.success(mergeResult(known, true));
            }
        }

        // ── 2. 分片齐了吗 ────────────────────────────────────────
        List<FileChunkInfoDO> chunks = chunkInfoMapper.selectByFileId(session.getId());
        int total = (session.getTotalChunks() != null) ? session.getTotalChunks() : 0;
        if (chunks.size() != total) {
            throw new BizException(ResponseCodeEnum.CHUNK_INCOMPLETE);
        }
        // ⚠️ 片数对了不代表序号对得上 —— 还得是 0..n-1 连续的一段。
        //    缺号的话拼出来的文件会「少一截」,大小对不上,内容也是乱的。
        for (int i = 0; i < chunks.size(); i++) {
            if (!Objects.equals(chunks.get(i).getChunkNumber(), i)) {
                log.warn("[customer-service] 合并请求:md5={} 分片序号不连续(第 {} 片是 {})",
                        fileMd5, i, chunks.get(i).getChunkNumber());
                throw new BizException(ResponseCodeEnum.CHUNK_INCOMPLETE);
            }
        }

        // ── 3. 拼起来 ────────────────────────────────────────────
        List<Path> chunkPaths = chunks.stream().map(c -> chunkStore.resolve(c.getChunkPath())).toList();
        MarkdownFileStore.StoredMarkdown stored;
        try {
            // ⚠️ 顺序不能乱:chunks 是按 chunk_number 升序查出来的,拼错顺序会拼出一份
            //    「每段都对、整体是乱的」文件。
            stored = fileStore.storeChunks(chunkPaths);
        } catch (IOException e) {
            log.error("[customer-service] 分片合并失败:md5={}", fileMd5, e);
            throw new BizException(ResponseCodeEnum.CHUNK_MERGE_FAILED);
        }

        // ── 4. 校验:内容对不对得上 ───────────────────────────────
        //    ⚠️ 这是整套分片上传的「最后一道保险」:MD5 或大小对不上,
        //    说明分片传漏了 / 传错了 / 被改过 —— 宁可报错,也别把一份残缺的文件塞进知识库。
        boolean sizeMismatch = stored.size() != session.getFileSize();
        if (!stored.md5().equals(fileMd5) || sizeMismatch) {
            // 拼出来的东西是垃圾,别留在磁盘上
            fileStore.delete(stored.relativePath());
            fileStorageMapper.markFailed(session.getId(),
                    AiCustomerServiceFileStorageMapper.STATUS_FAILED,
                    "合并后校验不通过(md5 或大小对不上)");
            log.warn("[customer-service] 合并校验不通过:md5={} 期望 md5={} 大小={},实际 md5={} 大小={}",
                    fileMd5, fileMd5, session.getFileSize(), stored.md5(), stored.size());
            throw new BizException(ResponseCodeEnum.CHUNK_CHECKSUM_MISMATCH);
        }
        // ⚠️ 拼出来的东西不是文本(把二进制改了个 .md 后缀传上来的)—— 和整文件上传一个待遇
        if (!stored.textLike()) {
            fileStore.delete(stored.relativePath());
            throw new BizException(ResponseCodeEnum.MD_FILE_NOT_TEXT);
        }

        // ── 5. 判重:库里已经有同一份内容了吗 ────────────────────
        //    ⚠️ 命中就复用,不重复入库、不重复向量化 —— embedding 接口按量计费,
        //    同一份文件向量化两遍就是白花一遍钱,向量表里还会多出一份重复的向量。
        AiCustomerServiceMdStorageDO duplicated = mapper.selectByFileHash(stored.sha256());
        if (duplicated != null) {
            // ⚠️ 拼出来的这个文件用不上了(要用的是库里那份),删掉 —— 别在磁盘上留一份重复的
            fileStore.delete(stored.relativePath());
            // 顺手把 MD5 补上:整文件上传时代的老数据没记 MD5,补上以后才享受得到秒传
            mapper.fillMd5(duplicated.getId(), fileMd5);
            fileStorageMapper.markMerged(session.getId(), duplicated.getId(),
                    duplicated.getFilePath(), AiCustomerServiceFileStorageMapper.STATUS_COMPLETED);
            cleanupChunks(session);
            log.info("[customer-service] 合并命中已有文件:md5={} 复用 id={}(不重复向量化)",
                    fileMd5, duplicated.getId());
            return Response.success(mergeResult(duplicated, true));
        }

        // ── 6. 登记进知识库 ──────────────────────────────────────
        AiCustomerServiceMdStorageDO record = AiCustomerServiceMdStorageDO.builder()
                .originalFileName(session.getFileName())
                .newFileName(stored.newFileName())
                // 存相对路径:根目录配在 yml 里,换机器只要改配置
                .filePath(stored.relativePath())
                .fileSize(stored.size())
                .fileHash(stored.sha256())
                // ⚠️ 这一列是秒传认人的关键:合并后必须记下来,否则以后再传同一份文件认不出来
                .fileMd5(fileMd5)
                // 只到「待处理」为止 —— 切分和向量化是异步线程的活
                .status(AiCustomerServiceMdStatusEnum.PENDING.getCode())
                .kbId(session.getKbId())
                .userId(null)
                .deleted(false)
                .build();
        try {
            mapper.insert(record);
        } catch (RuntimeException e) {
            // ⚠️ 入库失败 → 把刚拼出来的文件删掉(事务会回滚库里的改动,磁盘上的得自己管)
            fileStore.delete(stored.relativePath());
            log.error("[customer-service] 合并后入库失败:md5={}", fileMd5, e);
            throw new BizException(ResponseCodeEnum.UPLOAD_FILE_FAILED);
        }

        // ── 7. 会话推进到「已完成」 ───────────────────────────────
        //    ⚠️ 别留在「上传中」:留着的话,「文件检查」还会把它当成可续传的会话,
        //    前端拿着一个「分片都齐了」的会话去续传,会白传一遍。
        fileStorageMapper.markMerged(session.getId(), record.getId(), stored.relativePath(),
                AiCustomerServiceFileStorageMapper.STATUS_COMPLETED);

        // ── 8. 清分片(文件已经拼好了,碎片没用了)──────────────────
        cleanupChunks(session);

        // ── 9. 发「上传完成」事件 → 触发向量化 ───────────────────
        log.info("[customer-service] 合并完成:md5={} -> 知识库文件 id={}({} 字节)",
                fileMd5, record.getId(), record.getFileSize());
        publishUploadedEvent(record);

        return Response.success(mergeResult(record, false));
    }

    /**
     * 清掉一个会话的分片:库里的记录 + 磁盘上的文件。
     *
     * <p>⚠️ <b>清的是碎片,不是知识库里那个完整文件</b> —— 完整文件在 md 存储根目录下,不在这里。
     *
     * @param session 上传会话
     */
    private void cleanupChunks(AiCustomerServiceFileStorageDO session) {
        chunkInfoMapper.deleteByFileId(session.getId());
        chunkStore.deleteSession(session.getUploadId());
    }

    /** 合并结果 → 出参 */
    private static MergeFileRspVO mergeResult(AiCustomerServiceMdStorageDO record, boolean duplicated) {
        AiCustomerServiceMdStatusEnum status = AiCustomerServiceMdStatusEnum.of(record.getStatus());
        return MergeFileRspVO.builder()
                .mdStorageId(record.getId())
                .fileName(record.getOriginalFileName())
                .fileSize(record.getFileSize())
                .status(record.getStatus())
                .statusDesc((status != null) ? status.getDescription() : null)
                .duplicated(duplicated)
                .build();
    }

    /**
     * MD5 归一化:去空白 + 转小写 + 校验格式。
     *
     * <p>⚠️ <b>大小写必须归一</b>:前端可能传大写,库里存的是小写 ——
     * 不转的话大写 MD5 永远匹配不上,秒传形同虚设(前端还完全看不出为什么)。
     *
     * @param raw 前端传来的 MD5
     * @return 小写的 MD5
     */
    private static String normalizeMd5(String raw) {
        String md5 = StrUtil.trim(raw);
        if (StrUtil.isBlank(md5)) {
            // ⚠️ 控制器上的 @Valid 已经把空值挡在门外了(会给出「文件 MD5 不能为空」),
            //    这里只是给绕过控制器直接调服务的地方兜底 —— 总比甩一个 NPE 出去强。
            throw new BizException(ResponseCodeEnum.PARAM_NOT_VALID);
        }
        md5 = md5.toLowerCase(Locale.ROOT);
        if (!MD5_PATTERN.matcher(md5).matches()) {
            throw new BizException(ResponseCodeEnum.PARAM_NOT_VALID);
        }
        return md5;
    }

    /** 分片序号:必须是 0 起的非负数 */
    private static int requireChunkNumber(Integer chunkNumber) {        if (chunkNumber == null || chunkNumber < 0) {
            throw new BizException(ResponseCodeEnum.CHUNK_PARAM_INVALID);
        }
        return chunkNumber;
    }

    /** 必须为正数的参数(总片数 / 文件大小 / 分片大小) */
    private static long requirePositive(Long value, String what) {
        if (value == null || value <= 0) {
            log.warn("[customer-service] 分片参数不合法:{}={}", what, value);
            throw new BizException(ResponseCodeEnum.CHUNK_PARAM_INVALID);
        }
        return value;
    }

    /** 必须为正数的参数(总片数) */
    private static int requirePositive(Integer value, String what) {
        if (value == null || value <= 0) {
            log.warn("[customer-service] 分片参数不合法:{}={}", what, value);
            throw new BizException(ResponseCodeEnum.CHUNK_PARAM_INVALID);
        }
        return value;
    }

    /**
     * 挂一个「事务回滚就删文件」的钩子。
     *
     * <p>⚠️ <b>为什么需要它</b>:分片文件是在事务里落盘的 —— 事务回滚了(提交失败、
     * 后面某步抛异常),会话行没了,这片也就成了没人认领的碎片。回滚时顺手删掉,
     * 不用等清理任务来扫(清理任务扫的是「目录」,还得再等一个宽限期)。
     *
     * <p>⚠️ <b>没有事务时不挂</b>:单测里直接 new 出 service 调用,没有事务上下文 ——
     * 硬挂会抛 "TransactionSynchronizationManager not active"。
     *
     * @param relativePath 分片的相对路径
     */
    private void registerRollbackCleanup(String relativePath) {
        if (!TransactionSynchronizationManager.isSynchronizationActive()) {
            return;
        }
        TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
            @Override
            public void afterCompletion(int status) {
                if (status != TransactionSynchronization.STATUS_COMMITTED) {
                    chunkStore.delete(relativePath);
                }
            }
        });
    }

    @Override
    public PageResponse<MdFileVO> listFiles(MdFileListReqVO req) {
        MdFileListReqVO query = (req == null) ? new MdFileListReqVO() : req;
        int current = query.currentOrDefault();
        int size = query.sizeOrDefault();
        // ⚠️ offset 用 long 算:页码没有上限,(current - 1) * size 在 int 里会溢出成负数,
        //    PostgreSQL 直接报 "OFFSET must not be negative" —— 一个坏请求变成 500。
        long offset = (long) (current - 1) * size;

        // ⚠️ 文件名空白 = 不过滤:前端可能传空串(用户把输入框清空了但没点重置)。
        //    这里统一成 null,SQL 那边就不用再判空串了。
        String fileName = StrUtil.trimToNull(query.getFileName());
        // ⚠️ 起止日期**都含当天**:起 = 当天 00:00,止 = 次日 00:00(不含)—— SQL 里加一天。
        //    用户选「11 月 28 日」指的是那天一整天,不是那一瞬间。
        LocalDate startDate = query.getStartDate();
        LocalDate endDate = query.getEndDate();

        List<AiCustomerServiceMdStorageDO> rows = mapper.listFiles(
                query.getKbId(), query.getStatus(), fileName, startDate, endDate, size, offset);
        // ⚠️ 总数的过滤条件必须和上面**一字不差**,否则分页条上的总数对不上
        long total = mapper.countFiles(
                query.getKbId(), query.getStatus(), fileName, startDate, endDate);

        List<MdFileVO> files = rows.stream().map(MdFileVO::of).toList();
        log.info("[customer-service] 文件列表 current={} size={} fileName={} 日期=[{}, {}] 返回 {} 条(共 {} 条)",
                current, size, fileName, startDate, endDate, files.size(), total);
        // ⚠️ 翻页信息在信封层(data 是本页的数组)—— 和游标分页(CursorResponse)一个形状,
        //    前端拆信封的代码两边通用
        return PageResponse.of(files, total, current, size);
    }

    @Override
    public Response<Boolean> updateRemark(MdRemarkReqVO req) {
        // ⚠️ 只改 remark 一列:别用 updateById —— 它按实体里非 null 的字段拼 SET,
        //    哪天有人顺手多填一个字段,没打算改的值也一起被覆盖了。
        int affected = mapper.updateRemark(req.getId(), req.getRemark());
        if (affected == 0) {
            throw new BizException(ResponseCodeEnum.MD_FILE_NOT_FOUND);
        }
        log.info("[customer-service] 改备注 id={}", req.getId());
        return Response.success(Boolean.TRUE);
    }

    @Override
    @Transactional(rollbackFor = Exception.class)
    public Response<Boolean> deleteFile(MdDeleteReqVO req) {
        Long id = req.getId();

        // ── 1. 查文件记录 ────────────────────────────────────────
        AiCustomerServiceMdStorageDO record = mapper.selectById(id);
        if (record == null) {
            throw new BizException(ResponseCodeEnum.MD_FILE_NOT_FOUND);
        }

        // ── 2. 状态闸门:处理中的文件不许删 ────────────────────────
        //    ⚠️ 「待处理」「向量化中」的文件正被异步线程(轮询 / 事件)处理着:
        //       删掉它,那次向量化照样会跑完 —— embedding 接口照收钱,
        //       向量表里还会多出一份属于「已删文件」的向量。
        //       只有「已完成」「失败」的文件处在静止状态,删掉不会有副作用。
        AiCustomerServiceMdStatusEnum status = AiCustomerServiceMdStatusEnum.of(record.getStatus());
        if (status == null || status.isProcessing()) {
            // 状态认不出来(库里出现了表定义之外的值)也拦一下 —— 状态不明时保守处理
            throw new BizException(ResponseCodeEnum.MD_FILE_CANT_DELETE);
        }

        // ── 3. 删库里的行(唯一的事实来源)─────────────────────────
        int affected = mapper.deleteById(id);
        if (affected == 0) {
            // 并发:刚被别的请求删掉了
            throw new BizException(ResponseCodeEnum.MD_FILE_NOT_FOUND);
        }

        // ── 4. 删向量 ────────────────────────────────────────────
        //    ⚠️ 顺序:先删行、再删向量。反过来(先删向量)的话,
        //    第二步失败时第一步的效果已经提交了 —— 会出现「行还在、向量没了」:
        //    文件看着是好的,检索却什么都查不到。
        //    现在这个顺序里,向量删除失败会连着把行删除一起回滚(同一个事务),
        //    库里和向量表始终是一致的。
        //    ⚠️ 没有外键级联:向量表是框架(PGvector)建的,挂不上我们这张表的外键,
        //    得应用侧自己清 —— 删不掉的话,这些向量会一直留在检索的候选里,
        //    拿着一个已经删掉的知识库文件的内容去回答用户。
        //    ⚠️ 用框架的类型化过滤表达式,别拼字符串:字符串版本要先经 ANTLR 解析一遍
        //    (框架内部有缓存,但那是别人的缓存),而且拼错了是运行期才炸。
        vectorStore.delete(new FilterExpressionBuilder().eq("mdStorageId", id).build());

        // ── 5. 删磁盘上的文件 ────────────────────────────────────
        //    ⚠️ 磁盘上的文件是应用侧删的(数据库管不了文件系统)。
        //    删不掉也不能让整个请求失败 —— 库里已经没这行了,磁盘上留个文件只是占地方,
        //    记一条 WARN 就行。
        if (record.getFilePath() != null) {
            fileStore.delete(record.getFilePath());
        }
        log.info("[customer-service] 删除问答文件 id={} name={} status={}",
                id, record.getOriginalFileName(), record.getStatus());
        return Response.success(Boolean.TRUE);
    }

    /**
     * 是不是 Markdown 文件 —— 只看扩展名。
     *
     * <p>⚠️ <b>不看 Content-Type</b>:浏览器对 {@code .md} 的 MIME 类型五花八门
     * ({@code text/markdown}、{@code text/plain}、{@code application/octet-stream} 都见过),
     * 拿它当判据会把正常的上传拦下来。是不是二进制由 {@link MarkdownFileStore} 按内容判定。
     */
    private static boolean isMarkdown(String fileName) {
        return MARKDOWN_EXTENSION.equalsIgnoreCase(FileUtil.extName(fileName));
    }
}
