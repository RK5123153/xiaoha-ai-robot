package com.quanxiaoha.xiaohaairobot.service;

import cn.hutool.core.io.FileUtil;
import cn.hutool.core.util.StrUtil;
import com.quanxiaoha.xiaohaairobot.config.CustomerServiceProperties;
import com.quanxiaoha.xiaohaairobot.domain.dos.AiCustomerServiceFileStorageDO;
import com.quanxiaoha.xiaohaairobot.domain.dos.AiCustomerServiceMdStorageDO;
import com.quanxiaoha.xiaohaairobot.domain.dos.FileChunkInfoDO;
import com.quanxiaoha.xiaohaairobot.domain.mapper.AiCustomerServiceFileStorageMapper;
import com.quanxiaoha.xiaohaairobot.domain.mapper.AiCustomerServiceMdStorageMapper;
import com.quanxiaoha.xiaohaairobot.domain.mapper.CustomerServiceFileListMapper;
import com.quanxiaoha.xiaohaairobot.domain.mapper.FileChunkInfoMapper;
import com.quanxiaoha.xiaohaairobot.enums.AiCustomerServiceFileStatusEnum;
import com.quanxiaoha.xiaohaairobot.enums.AiCustomerServiceMdStatusEnum;
import com.quanxiaoha.xiaohaairobot.enums.ResponseCodeEnum;
import com.quanxiaoha.xiaohaairobot.event.AiCustomerServiceMdReadyEvent;
import com.quanxiaoha.xiaohaairobot.exception.BizException;
import com.quanxiaoha.xiaohaairobot.model.vo.customer.CheckFileReqVO;
import com.quanxiaoha.xiaohaairobot.model.vo.customer.CheckFileRspVO;
import com.quanxiaoha.xiaohaairobot.model.vo.customer.ChunkUploadReqVO;
import com.quanxiaoha.xiaohaairobot.model.vo.customer.ChunkUploadRspVO;
import com.quanxiaoha.xiaohaairobot.model.vo.customer.MdDeleteReqVO;
import com.quanxiaoha.xiaohaairobot.model.vo.customer.MdFileListReqVO;
import com.quanxiaoha.xiaohaairobot.model.vo.customer.MdFileVO;
import com.quanxiaoha.xiaohaairobot.model.vo.customer.MdRemarkReqVO;
import com.quanxiaoha.xiaohaairobot.model.vo.customer.MdReVectorizeReqVO;
import com.quanxiaoha.xiaohaairobot.model.vo.customer.MdUploadRspVO;
import com.quanxiaoha.xiaohaairobot.model.vo.customer.MergeFileReqVO;
import com.quanxiaoha.xiaohaairobot.model.vo.customer.MergeFileRspVO;
import com.quanxiaoha.xiaohaairobot.model.vo.customer.UploadDeleteReqVO;
import com.quanxiaoha.xiaohaairobot.support.FileChunkStore;
import com.quanxiaoha.xiaohaairobot.support.KnowledgeFileType;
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
 * AI 智能客服业务实现 —— 知识库问答文件的上传。
 *
 * <p>处理链路:校验 → 落盘(顺带算 hash、判二进制)→ 判重 → 入库 → 发布「上传完成」事件。
 *
 * <p>⚠️ <b>支持的格式不止 Markdown</b>:Markdown / PDF / Word / TXT 都收,
 * 白名单统一在 {@link KnowledgeFileType} 里(上传、落盘、读取三处都以它为准)。
 *
 * <p>⚠️ <b>落盘和入库之间有回滚</b>:入库失败要把刚写的文件删掉,反之亦然。
 * 两边对不上(有文件没记录 / 有记录没文件)都是「谁也管不着」的孤儿数据 ——
 * 前者会在磁盘上越攒越多,后者会让向量化线程拿着一个不存在的文件去干活。
 */
@Service
@Slf4j
public class CustomerServiceImpl implements CustomerService {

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

    /** 文件列表 Mapper —— 把「知识库文件」和「没合并完的上传会话」列成一张表 */
    private final CustomerServiceFileListMapper fileListMapper;

    /** 分片落盘仓库 */
    private final FileChunkStore chunkStore;

    /** 文件落盘仓库 */
    private final MarkdownFileStore fileStore;

    /** 向量库 —— 删文件时要把这个文件的向量一并清掉 */
    private final VectorStore vectorStore;

    /** ES 文档块 —— 删文件时要把这个文件在 ES 里的块一并清掉 */
    private final EsChunkService esChunkService;

    /** ES 那一路的配置(开关) */
    private final CustomerServiceProperties.Elasticsearch esConfig;

    /** 事件发布器 —— 上传完成后把「文件已入库」这个事实发出去 */
    private final ApplicationEventPublisher eventPublisher;

    /** 独立事务的那几个写入(失败标记要在外层回滚之后依然留下) */
    private final FileUploadTxService uploadTxService;

    /** 知识库 —— 「这个文件属于哪个库」「没指定时落到哪个库」的答案都在这儿 */
    private final KnowledgeBaseService knowledgeBaseService;

    /** 单文件大小上限(字节) */
    private final long maxFileSize;

    /** 上传会话的有效期(小时)—— 每次传片都往后推 */
    private final int chunkExpireHours;

    public CustomerServiceImpl(AiCustomerServiceMdStorageMapper mapper,
                               AiCustomerServiceFileStorageMapper fileStorageMapper,
                               FileChunkInfoMapper chunkInfoMapper,
                               CustomerServiceFileListMapper fileListMapper,
                               FileChunkStore chunkStore,
                               MarkdownFileStore fileStore,
                               VectorStore vectorStore,
                               EsChunkService esChunkService,
                               ApplicationEventPublisher eventPublisher,
                               FileUploadTxService uploadTxService,
                               KnowledgeBaseService knowledgeBaseService,
                               CustomerServiceProperties properties) {
        this.mapper = mapper;
        this.fileStorageMapper = fileStorageMapper;
        this.chunkInfoMapper = chunkInfoMapper;
        this.fileListMapper = fileListMapper;
        this.chunkStore = chunkStore;
        this.fileStore = fileStore;
        this.vectorStore = vectorStore;
        this.esChunkService = esChunkService;
        this.eventPublisher = eventPublisher;
        this.uploadTxService = uploadTxService;
        this.knowledgeBaseService = knowledgeBaseService;
        this.maxFileSize = properties.getMaxFileSize();
        this.chunkExpireHours = properties.getChunkExpireHours();
        this.esConfig = properties.getElasticsearch();
    }

    @Override
    public Response<MdUploadRspVO> uploadFile(MultipartFile file, Long kbId) {
        // ── 1. 校验 ──────────────────────────────────────────────
        if (file == null || file.isEmpty()) {
            throw new BizException(ResponseCodeEnum.UPLOAD_FILE_EMPTY);
        }
        // 原始文件名:去掉首尾空白;空的话当「没传文件」
        String originalFileName = StrUtil.trim(file.getOriginalFilename());
        if (StrUtil.isBlank(originalFileName)) {
            throw new BizException(ResponseCodeEnum.UPLOAD_FILE_EMPTY);
        }
        // ⚠️ 格式白名单只看扩展名(Markdown / PDF / Word / TXT)——
        //    内容对不对得上,落盘之后按文件头再核一道(见下面)
        KnowledgeFileType fileType = requireSupportedType(originalFileName);
        long fileSize = file.getSize();
        if (fileSize > maxFileSize) {
            throw new BizException(ResponseCodeEnum.UPLOAD_FILE_TOO_LARGE);
        }

        // ── 2. 落盘(一次读盘:算 SHA-256 + 判二进制 + 写文件)────────
        MarkdownFileStore.StoredFile stored;
        try {
            stored = fileStore.store(file, fileType.primaryExtension());
        } catch (IOException e) {
            log.error("[customer-service] 问答文件落盘失败:{}", originalFileName, e);
            throw new BizException(ResponseCodeEnum.UPLOAD_FILE_FAILED);
        }

        // ⚠️ 内容和扩展名对不上(把 .docx 改名成 .pdf 传上来)—— 刚写的文件得删掉,
        //    不然知识库目录里躺着一个谁也解不开的坏文件。
        if (!fileType.contentMatches(stored.head())) {
            fileStore.delete(stored.relativePath());
            log.warn("[customer-service] 文件内容和扩展名对不上:{} (按 {} 解析)", originalFileName, fileType);
            throw new BizException(ResponseCodeEnum.FILE_CONTENT_MISMATCH);
        }

        // ⚠️ 文本格式的内容不是文本(把二进制改了个 .md/.txt 后缀传上来的)——
        //    PDF / Word 本身就是二进制,那道检查只对文本格式有意义。
        if (fileType.isTextBased() && !stored.textLike()) {
            fileStore.delete(stored.relativePath());
            throw new BizException(ResponseCodeEnum.FILE_NOT_TEXT);
        }

        // ── 3. 判重(按内容 hash,不是按文件名)────────────────────
        //    ⚠️ 判重放在落盘之后:为了算 hash 得先把内容过一遍,而 MultipartFile 的流
        //    读两遍不一定都安全(取决于容器怎么存临时文件)。先落盘再查库,
        //    只用一遍流,代价是重复上传会白写一次文件 —— 重复是少数情况,这个取舍划算。
        AiCustomerServiceMdStorageDO duplicated = mapper.selectByFileHash(stored.sha256());
        if (duplicated != null) {
            fileStore.delete(stored.relativePath());
            log.warn("[customer-service] 问答文件重复上传,已拒:{} (已有记录 id={})",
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
                // ⚠️ 所属知识库不能留 null:「不属于任何知识库」的文件,按库过滤时会被一起挡掉
                //    (症状:用户选了知识库 1,却发现自己刚传的文件「查不到」)。
                //    没指定就落到默认知识库。
                .kbId(knowledgeBaseService.resolveKbId(kbId))
                // 上传人留 null:本项目还没接鉴权
                .userId(null)
                .deleted(false)
                .build();
        try {
            mapper.insert(record);
        } catch (RuntimeException e) {
            // ⚠️ 入库失败 → 把刚写的文件删掉,别留孤儿文件
            fileStore.delete(stored.relativePath());
            log.error("[customer-service] 问答文件入库失败:{}", originalFileName, e);
            throw new BizException(ResponseCodeEnum.UPLOAD_FILE_FAILED);
        }

        log.info("[customer-service] 问答文件上传成功:{} ({} 格式) -> {} ({} 字节, id={})",
                originalFileName, fileType, stored.relativePath(), stored.size(), record.getId());

        // ── 5. 发布「文件已就绪」事件 ────────────────────────────
        //    ⚠️ 上传接口只负责「报告事实」,不负责「处理」:
        //    向量化由订阅方在自己的线程上做(见 AiCustomerServiceMdReadyListener),
        //    上传请求不会被调 embedding 接口的耗时拖住。
        publishReadyEvent(record);

        return Response.success(MdUploadRspVO.of(record));
    }

    /**
     * 发布「文件已就绪」事件 —— 订阅者会去切分 + 向量化。
     *
     * <p>⚠️ <b>发事件失败不能让上传失败</b>:文件已经落盘入库了(状态「待处理」),
     * 用户该拿到的响应一个都不能少。事件只是<b>快车道</b>——
     * 真丢了,轮询线程下一轮也会把这份文件领走(见 {@code MdVectorizeService#poll})。
     *
     * @param record 已就绪的记录
     */
    private void publishReadyEvent(AiCustomerServiceMdStorageDO record) {
        try {
            eventPublisher.publishEvent(new AiCustomerServiceMdReadyEvent(
                    record.getId(), record.getFilePath(), record.getOriginalFileName()));
        } catch (RuntimeException e) {
            log.warn("[customer-service] 发布就绪事件失败(id={}),文件本身不受影响,交给轮询兜底:{}",
                    record.getId(), e.getMessage());
        }
    }

    @Override
    public Response<CheckFileRspVO> checkFile(CheckFileReqVO req) {
        String fileMd5 = normalizeMd5(req.getFileMd5());
        // ⚠️ 没指定知识库 → 默认知识库:同一个文件在不同知识库下是两条独立的记录
        //    (秒传/续传都按 (MD5, 知识库) 定位会话)
        Long kbId = knowledgeBaseService.resolveKbId(req.getKbId());

        // ── ① 内容已经在知识库里 → 秒传 ──────────────────────────
        //    判据是「这个内容有没有入库」,和整文件上传那边的 SHA-256 判重是同一个口径:
        //    同一份内容在库里已经有了,再传一遍就是重复。
        AiCustomerServiceMdStorageDO known = mapper.selectByMd5(fileMd5);
        if (known != null) {
            log.info("[customer-service] 文件检查 md5={} → 秒传(知识库里已有 id={})", fileMd5, known.getId());
            return Response.success(CheckFileRspVO.builder()
                    .exists(true)
                    .needUpload(false)
                    .needMerge(false)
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
                    .needMerge(false)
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
                    .needMerge(false)
                    .uploadedChunks(List.of())
                    .build());
        }

        // ── ③ 有会话:分两种情况告诉前端下一步干什么 ────────────────
        List<Integer> uploaded = chunkInfoMapper.selectChunkNumbers(session.getId());
        int total = (session.getTotalChunks() != null) ? session.getTotalChunks() : 0;
        // ⚠️ needUpload 的语义是「还有片没传」,不是「这个文件在不在」:
        //    分片都齐了(只差合并)时,前端不用再传任何一片,直接去调合并接口。
        boolean allUploaded = total > 0 && uploaded.size() >= total;
        if (allUploaded) {
            // ⚠️ **「片全齐了、但从没合并」—— 这是一个真实的中间状态**:
            //    客户端在「传完最后一片」和「调合并接口」之间刷新了页面/断了网,
            //    就会留下这样一个会话。文件**还没进知识库**。
            //    所以这里必须明确告诉前端「去合并」——
            //    只报 needUpload=false 的话,前端会当成秒传直接收工,
            //    文件就永远进不了知识库(用户看到的是「上传成功了,列表里却查不到」)。
            log.info("[customer-service] 文件检查 md5={} kbId={} → 分片已齐({}/{}),只差合并",
                    fileMd5, kbId, uploaded.size(), total);
            return Response.success(CheckFileRspVO.builder()
                    .exists(true)
                    .needUpload(false)
                    .needMerge(true)
                    .uploadedChunks(uploaded)
                    .totalChunks(total)
                    .uploadId(session.getUploadId())
                    .build());
        }
        log.info("[customer-service] 文件检查 md5={} kbId={} → 断点续传(已传 {}/{} 片)",
                fileMd5, kbId, uploaded.size(), total);
        return Response.success(CheckFileRspVO.builder()
                .exists(true)
                .needUpload(true)
                .needMerge(false)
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
        // ⚠️ 格式白名单和整文件上传是同一套:分片上传只是把「传」拆成了几片,
        //    拼出来的还是同一个文件 —— 两边的准入标准必须一致,
        //    不然就会出现「分片能传、合并后却不是知识库能读的文件」。
        requireSupportedType(fileName);
        // ⚠️ 没指定知识库 → 默认知识库(会话按 (MD5, 知识库) 定位,两边必须算同一个)
        Long kbId = knowledgeBaseService.resolveKbId(req.getKbId());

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
            // ⚠️ 入库失败 → 把刚落的分片删掉,别留孤儿文件(磁盘上有个谁也管不着的碎片)。
            //    ⚠️ 但**只删「这次新建的」**:同一片可能之前已经传成功过(前端重传),
            //    那条成功的记录还在库里、还指着这个文件 —— 把它删了,库里就成了
            //    一条「指向不存在文件」的记录:「文件检查」告诉前端「这片传过了」,
            //    合并时却读不到它 → <b>会话卡死,谁也救不回来</b>。
            if (!stored.existed()) {
                chunkStore.delete(stored.relativePath());
            }
            log.error("[customer-service] 分片入库失败:md5={} 第 {} 片", fileMd5, chunkNumber, e);
            throw new BizException(ResponseCodeEnum.UPLOAD_FILE_FAILED);
        }

        // ⚠️ <b>这里不挂「事务回滚就删文件」的钩子</b>:
        //    钩子分不清「这次新建的文件」和「之前就传成功过的文件」——
        //    后者被删掉的话,库里就成了一条「指向不存在文件」的记录,会话就此卡死。
        //    留着它最坏只是多占一个分片大小的磁盘空间(路径是确定的,下次传同一片就覆盖掉了),
        //    而会话合并成功 / 过期清理时整个目录都会被删掉 —— 划不来。

        // ── 5. 刷新进度 + 给会话续命 ─────────────────────────────
        //    ⚠️ 计数按分片表里实际有几片算(不是自己 +1):分片是并行传的,
        //    自己 +1 在并发下永远追不上真实进度。
        //    ⚠️ 这一步顺带把新计数带回来了,不用再单独查一次。
        Integer refreshed = fileStorageMapper.refreshUploadedChunks(session.getId());
        fileStorageMapper.extendExpire(session.getId(), chunkExpireHours);
        long uploaded = (refreshed != null) ? refreshed : chunkInfoMapper.countByFileId(session.getId());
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
     * <p>⚠️ <b>并发下会撞唯一索引</b>:两个分片同时到达,都发现「没有会话」,都去建 ——
     * 唯一索引 {@code uk_file_storage_active_md5}(同一 (内容, 知识库) 只允许一条活跃会话)
     * 只会放行一个。这<b>不是</b>异常情况,是并行上传的常态。
     *
     * <p>⚠️ <b>这里绝不能靠「捕获唯一键异常 → 再查一次」来兜底</b>(本项目踩过的坑):
     * PostgreSQL 里一条语句违反约束后<b>整个事务就被作废了</b>,后面任何语句都报
     * {@code "current transaction is aborted"}。也就是说那种写法查的不是「对方建好的那条」,
     * 而是一条<b>必然失败</b>的语句 —— 并行上传时第二个请求必然 500。
     * 现在改成 {@code ON CONFLICT DO NOTHING}(见
     * {@code AiCustomerServiceFileStorageMapper#insertSessionIfAbsent}):不抛异常、事务不受影响,
     * 返回 null 就是「没插进去,已经有活跃会话了」,这时候去把那条找出来接着用。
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

        Long newId = fileStorageMapper.insertSessionIfAbsent(record);
        if (newId != null) {
            record.setId(newId);
            return record;
        }

        // ── 已经有活跃会话了 —— 找出占着坑位的那条 ────────────────
        // ⚠️ 用「不看过期」的那个查询:唯一索引的条件里没有 expire_time,
        //    一条过期的会话照样占着坑位,新的会话照样建不出来。
        AiCustomerServiceFileStorageDO blocker = fileStorageMapper.selectBlockingByMd5(fileMd5, kbId);
        if (blocker == null) {
            // 占坑的那条刚被清掉(清理任务 / 别的请求)—— 再试一次
            newId = fileStorageMapper.insertSessionIfAbsent(record);
            if (newId == null) {
                throw new BizException(ResponseCodeEnum.CHUNK_SESSION_NOT_FOUND);
            }
            record.setId(newId);
            return record;
        }

        if (isExpired(blocker)) {
            // ⚠️ 占坑的那条已经过期了 —— 它还在占着唯一索引的位置,新的会话建不出来。
            //    用户传了一半就走了、第二天想重传同一份文件,就会卡在这儿。
            //    (清理任务最多十分钟才跑一轮,在那之前谁都传不上去。)
            //    清掉它(连同它的分片记录),让出坑位,重新建一条干净的。
            chunkInfoMapper.deleteByFileId(blocker.getId());
            fileStorageMapper.deleteById(blocker.getId());
            newId = fileStorageMapper.insertSessionIfAbsent(record);
            if (newId == null) {
                // 有人同时把坑抢走了 —— 那就用他的
                AiCustomerServiceFileStorageDO concurrent =
                        fileStorageMapper.selectBlockingByMd5(fileMd5, kbId);
                if (concurrent == null) {
                    throw new BizException(ResponseCodeEnum.CHUNK_SESSION_NOT_FOUND);
                }
                return concurrent;
            }
            record.setId(newId);
            log.info("[customer-service] 清掉了占坑的过期会话(id={}),重建会话 md5={}", blocker.getId(), fileMd5);
            return record;
        }

        // 别人抢先建好了,而且还活着 —— 接着用这条(并行上传的常态)
        log.info("[customer-service] 上传会话被别人抢先建了(md5={}),接着用这条 id={}", fileMd5, blocker.getId());
        return blocker;
    }

    /**
     * 会话过期了没 —— 过期时间之前算有效。
     *
     * @param session 上传会话
     * @return true = 已经过期
     */
    private static boolean isExpired(AiCustomerServiceFileStorageDO session) {
        Instant expireTime = session.getExpireTime();
        return expireTime != null && expireTime.isBefore(Instant.now());
    }

    @Override
    @Transactional(rollbackFor = Exception.class)
    public Response<MergeFileRspVO> mergeFile(MergeFileReqVO req) {
        String fileMd5 = normalizeMd5(req.getFileMd5());
        // ⚠️ 没指定知识库 → 默认知识库(找会话要和上传时算出来的同一个)
        Long kbId = knowledgeBaseService.resolveKbId(req.getKbId());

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
        //    ⚠️ 格式取会话上记的那个(建会话时按文件名定的):
        //    拼出来的文件要和用户传的是同一个格式,不然落盘后缀和内容对不上。
        KnowledgeFileType fileType = requireSupportedType(session.getFileName());
        List<Path> chunkPaths = chunks.stream().map(c -> chunkStore.resolve(c.getChunkPath())).toList();
        MarkdownFileStore.StoredFile stored;
        try {
            // ⚠️ 顺序不能乱:chunks 是按 chunk_number 升序查出来的,拼错顺序会拼出一份
            //    「每段都对、整体是乱的」文件。
            stored = fileStore.storeChunks(chunkPaths, fileType.primaryExtension());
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
            // ⚠️ 「标记失败」必须写在**独立事务**里:下面这行 throw 会让外层事务整个回滚,
            //    同一个事务里的 UPDATE 会被一起回滚掉 —— 会话就永远停在「上传中」,
            //    一直占着唯一索引 uk_file_storage_active_md5 的坑位,这份文件再也传不上去。
            uploadTxService.markFailed(session.getId(),
                    AiCustomerServiceFileStorageMapper.STATUS_FAILED,
                    "合并后校验不通过(md5 或大小对不上)");
            log.warn("[customer-service] 合并校验不通过:md5={} 期望 md5={} 大小={},实际 md5={} 大小={}",
                    fileMd5, fileMd5, session.getFileSize(), stored.md5(), stored.size());
            throw new BizException(ResponseCodeEnum.CHUNK_CHECKSUM_MISMATCH);
        }
        // ⚠️ 内容和扩展名对不上 / 文本格式的内容不是文本 —— 和整文件上传一个待遇
        if (!fileType.contentMatches(stored.head())) {
            fileStore.delete(stored.relativePath());
            throw new BizException(ResponseCodeEnum.FILE_CONTENT_MISMATCH);
        }
        if (fileType.isTextBased() && !stored.textLike()) {
            fileStore.delete(stored.relativePath());
            throw new BizException(ResponseCodeEnum.FILE_NOT_TEXT);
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

        // ── 9. 发「文件已就绪」事件 → 触发向量化 ──────────────────
        log.info("[customer-service] 合并完成:md5={} -> 知识库文件 id={}({} 字节)",
                fileMd5, record.getId(), record.getFileSize());
        publishReadyEvent(record);

        return Response.success(mergeResult(record, false));
    }

    /**
     * 清掉一个会话的分片:库里的记录 + 磁盘上的文件。
     *
     * <p>⚠️ <b>清的是碎片,不是知识库里那个完整文件</b> —— 完整文件在 md 存储根目录下,不在这里。
     *
     * <p>⚠️ <b>磁盘上的文件要等事务提交之后再删</b>:删文件不是事务性的操作,
     * 删完再回滚的话,库里的分片记录回来了、文件却没了 ——
     * 「文件检查」告诉前端「这片传过了」,合并时却读不到它,会话就此卡死。
     * 所以:<b>库里的行</b>在事务里删(跟着一起回滚,不会有问题),
     * <b>磁盘上的文件</b>挂到「提交之后」再删。
     *
     * @param session 上传会话
     */
    private void cleanupChunks(AiCustomerServiceFileStorageDO session) {
        chunkInfoMapper.deleteByFileId(session.getId());
        deleteChunkFilesAfterCommit(session.getUploadId());
    }

    /**
     * 事务提交之后再删磁盘上的分片目录。
     *
     * <p>⚠️ <b>没有事务上下文时直接删</b>:单元测试是手工 new 出 service 调的(没有 Spring 代理),
     * 拿不到「提交之后」这个时机 —— 这时候直接删,行为和以前一样。
     *
     * @param uploadId 上传会话 ID(分片目录名)
     */
    private void deleteChunkFilesAfterCommit(String uploadId) {
        if (!TransactionSynchronizationManager.isSynchronizationActive()) {
            chunkStore.deleteSession(uploadId);
            return;
        }
        TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
            @Override
            public void afterCommit() {
                chunkStore.deleteSession(uploadId);
            }
        });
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
    private static int requireChunkNumber(Integer chunkNumber) {
        if (chunkNumber == null || chunkNumber < 0) {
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

        // ⚠️ 列表里混着两种行(知识库文件 + 没合并完的上传会话)—— SQL 里 UNION 出来的,
        //    状态码也已经换算成列表统一的那一套(见 FileListStatusEnum)。
        List<MdFileVO> rows = fileListMapper.listFiles(
                query.getKbId(), query.getStatus(), fileName, startDate, endDate, size, offset);
        // ⚠️ 总数的过滤条件必须和上面**一字不差**,否则分页条上的总数对不上
        long total = fileListMapper.countFiles(
                query.getKbId(), query.getStatus(), fileName, startDate, endDate);

        // 「人类可读的大小」「状态说明」不是数据库里的列,服务层补上
        List<MdFileVO> files = rows.stream().map(MdFileVO::fillDerived).toList();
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
    public Response<Boolean> reVectorize(MdReVectorizeReqVO req) {
        Long id = req.getId();

        // ── 1. 查文件记录 ────────────────────────────────────────
        AiCustomerServiceMdStorageDO record = mapper.selectById(id);
        if (record == null) {
            throw new BizException(ResponseCodeEnum.MD_FILE_NOT_FOUND);
        }

        // ── 2. 状态闸门:处理中的文件不许重建 ──────────────────────
        //    ⚠️ 和删除是同一个道理:「待处理」「向量化中」说明异步线程正拿着它干活。
        //       这时候再打回「待处理」,它就会被处理两遍 ——
        //       embedding 接口照收钱,向量表里还会多出一份重复的向量。
        AiCustomerServiceMdStatusEnum status = AiCustomerServiceMdStatusEnum.of(record.getStatus());
        if (status == null || status.isProcessing()) {
            throw new BizException(ResponseCodeEnum.MD_FILE_CANT_RE_VECTOR);
        }

        // ── 3. 打回「待处理」─────────────────────────────────────
        //    ⚠️ 这一步同时把 chunk_count / vector_count / error_msg 清了:
        //       那三列说的是「上一次处理的结果」,重来一遍之前它们是过期的。
        int reset = mapper.resetToPending(id,
                AiCustomerServiceMdStorageMapper.STATUS_PENDING,
                AiCustomerServiceMdStorageMapper.STATUS_COMPLETED,
                AiCustomerServiceMdStorageMapper.STATUS_FAILED);
        if (reset == 0) {
            // 并发:刚被别人领走了(状态已经变成「处理中」)
            throw new BizException(ResponseCodeEnum.MD_FILE_CANT_RE_VECTOR);
        }

        // ── 4. 发事件 → 订阅者异步领走它,重新切分 + 重新向量化 ──
        //    ⚠️ 事件是<b>快车道</b>:它把等待从「轮询间隔(默认 15 秒)」压到几乎为零。
        //       真丢了也不怕:文件在库里是「待处理」,轮询线程下一轮自然会把它领走。
        //    ⚠️ 旧的向量会被清掉(见 MdVectorizeService#vectorize)——
        //       不清的话,老切法多出来的那几块会永远留在向量表里,
        //       照样被检索到、照样被当成引用出处给用户看。
        publishReadyEvent(record);

        log.info("[customer-service] 重新切分排队: id={}, name={}", id, record.getOriginalFileName());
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

        // ── 3. 先记住「这次上传留下的会话」────────────────────────
        //    ⚠️ **必须赶在删知识库文件之前查**:表上有外键 fk_file_storage_md
        //       (md_storage_id → 知识库文件 id),ON DELETE SET NULL ——
        //       知识库文件一删,会话上的 md_storage_id 就被置空了,
        //       到时候就认不出哪条会话是这次上传留下的(只能靠 MD5 猜,会误伤别的上传)。
        List<AiCustomerServiceFileStorageDO> uploadSessions = fileStorageMapper.selectByMdStorageId(id);

        // ── 4. 删库里的行(唯一的事实来源)─────────────────────────
        int affected = mapper.deleteById(id);
        if (affected == 0) {
            // 并发:刚被别的请求删掉了
            throw new BizException(ResponseCodeEnum.MD_FILE_NOT_FOUND);
        }

        // ── 5. 删向量 ────────────────────────────────────────────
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

        // ── 5.5 双删 ES(关键词召回那一路)──────────────────────────
        //    ⚠️ 上传时往 ES 写了一份,删文件就得把它清掉 ——
        //    不清的话这些块还留在索引里,照样会被关键词召回捞上来,
        //    照样会被当成引用出处给用户看(内容属于一个已经删掉的知识库文件)。
        //    ⚠️ 失败只记日志、不让请求失败:ES 索引里留一份孤儿块,
        //    比「删文件这个动作直接报错」轻得多(检索侧还有「文件还在不在」的核对兜底)。
        if (esConfig.isEnabled()) {
            try {
                esChunkService.deleteByFileId(id);
            } catch (Exception esEx) {
                log.error("[customer-service] ES 双删失败, fileId={}", id, esEx);
            }
        }

        // ── 6. 删磁盘上的文件 ────────────────────────────────────
        //    ⚠️ 磁盘上的文件是应用侧删的(数据库管不了文件系统)。
        //    删不掉也不能让整个请求失败 —— 库里已经没这行了,磁盘上留个文件只是占地方,
        //    记一条 WARN 就行。
        if (record.getFilePath() != null) {
            fileStore.delete(record.getFilePath());
        }

        // ── 7. 清掉这次上传留下的会话(连同分片目录和分片记录)─────
        //    ⚠️ 正常路径上分片在合并成功时就清过了(见 cleanupChunks),这里是兜底:
        //    合并校验失败、或者删分片目录那一步失败(Windows 上文件正被打开就删不掉)时,
        //    碎片会一直躺在磁盘上。文件都删了,碎片没理由还留着。
        //    ⚠️ 只清「合并出这个文件」的那条会话(第 3 步查出来的):
        //    同一份内容的另一次上传(传到别的知识库、或者还没合并)不归这次删除管 ——
        //    把它删了,别人正在传的上传就断了。
        cleanupUploadSessions(uploadSessions);

        log.info("[customer-service] 删除问答文件 id={} name={} status={}",
                id, record.getOriginalFileName(), record.getStatus());
        return Response.success(Boolean.TRUE);
    }

    /**
     * 清掉一次上传留下的会话 —— 会话行 + 分片记录 + 磁盘上的分片目录。
     *
     * <p>⚠️ <b>库里的行在事务里删,磁盘上的文件等事务提交之后再删</b>:
     * 删文件不是事务性的操作,删完再回滚的话,库里的分片记录回来了、文件却没了 ——
     * 「文件检查」告诉前端「这片传过了」,合并时却读不到它,会话就此卡死。
     * (和 {@link #cleanupChunks} 同一个道理。)
     *
     * @param sessions 要清掉的上传会话
     */
    private void cleanupUploadSessions(List<AiCustomerServiceFileStorageDO> sessions) {
        for (AiCustomerServiceFileStorageDO session : sessions) {
            // ⚠️ 先删分片记录、再删会话行:反过来的话,中途崩了会剩一条「指向不存在文件」的记录。
            //    (分片记录那一张表上有外键 ON DELETE CASCADE,删会话行本来也会带走它们,
            //     这里显式删一遍,是让意图写在代码里 —— 换数据库/换表结构时也不会漏。)
            chunkInfoMapper.deleteByFileId(session.getId());
            fileStorageMapper.deleteById(session.getId());
            deleteChunkFilesAfterCommit(session.getUploadId());
        }
    }

    @Override
    @Transactional(rollbackFor = Exception.class)
    public Response<Boolean> deleteUpload(UploadDeleteReqVO req) {
        Long id = req.getId();

        // ── 1. 找这条上传会话 ────────────────────────────────────
        AiCustomerServiceFileStorageDO session = fileStorageMapper.selectById(id);
        if (session == null) {
            throw new BizException(ResponseCodeEnum.CHUNK_SESSION_NOT_FOUND);
        }
        // ⚠️ 已经合并进知识库的会话不走这条路:它的内容已经是知识库文件了,
        //    只删会话的话,知识库里会留下一个没有源文件的记录。
        //    要删得走「删知识库文件」(那条路会把会话一起清掉)。
        if (session.getMdStorageId() != null) {
            throw new BizException(ResponseCodeEnum.UPLOAD_ALREADY_MERGED);
        }

        // ── 2. 清分片记录 + 会话行(跟着事务一起回滚)────────────
        //    ⚠️ 先删记录再删会话行:反过来的话,中途崩了会剩一条「指向不存在文件」的记录。
        chunkInfoMapper.deleteByFileId(id);
        fileStorageMapper.deleteById(id);

        // ── 3. 清磁盘上的分片目录 ───────────────────────────────
        //    ⚠️ 等事务提交之后再删 —— 理由见 cleanupMergedSession 的说明。
        deleteChunkFilesAfterCommit(session.getUploadId());

        log.info("[customer-service] 删除上传会话 id={} uploadId={} name={} 已传 {}/{} 片",
                id, session.getUploadId(), session.getFileName(),
                session.getUploadedChunks(), session.getTotalChunks());
        return Response.success(Boolean.TRUE);
    }

    /**
     * 校验文件格式 —— 知识库只收白名单里的那几种。
     *
     * <p>⚠️ <b>只看扩展名</b>:不看 Content-Type —— 浏览器对同一个后缀给的 MIME 类型
     * 五花八门({@code .md} 见过 {@code text/markdown}、{@code text/plain}、
     * {@code application/octet-stream}),拿它当判据会把正常的上传拦下来。
     * 内容对不对得上,落盘之后按文件头再核一道(见 {@link KnowledgeFileType#contentMatches})。
     *
     * @param fileName 原始文件名
     * @return 文件格式
     * @throws BizException 格式不在白名单里
     */
    private static KnowledgeFileType requireSupportedType(String fileName) {
        KnowledgeFileType type = KnowledgeFileType.of(fileName);
        if (type == null) {
            throw new BizException(ResponseCodeEnum.UNSUPPORTED_FILE_TYPE);
        }
        return type;
    }
}
