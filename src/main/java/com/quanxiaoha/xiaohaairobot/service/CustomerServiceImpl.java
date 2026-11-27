package com.quanxiaoha.xiaohaairobot.service;

import cn.hutool.core.io.FileUtil;
import cn.hutool.core.util.StrUtil;
import com.quanxiaoha.xiaohaairobot.config.CustomerServiceProperties;
import com.quanxiaoha.xiaohaairobot.domain.dos.AiCustomerServiceMdStorageDO;
import com.quanxiaoha.xiaohaairobot.domain.mapper.AiCustomerServiceMdStorageMapper;
import com.quanxiaoha.xiaohaairobot.enums.AiCustomerServiceMdStatusEnum;
import com.quanxiaoha.xiaohaairobot.enums.ResponseCodeEnum;
import com.quanxiaoha.xiaohaairobot.event.AiCustomerServiceMdUploadedEvent;
import com.quanxiaoha.xiaohaairobot.exception.BizException;
import com.quanxiaoha.xiaohaairobot.model.vo.customer.MdDeleteReqVO;
import com.quanxiaoha.xiaohaairobot.model.vo.customer.MdFileListReqVO;
import com.quanxiaoha.xiaohaairobot.model.vo.customer.MdFileVO;
import com.quanxiaoha.xiaohaairobot.model.vo.customer.MdRemarkReqVO;
import com.quanxiaoha.xiaohaairobot.model.vo.customer.MdUploadRspVO;
import com.quanxiaoha.xiaohaairobot.support.MarkdownFileStore;
import com.quanxiaoha.xiaohaairobot.utils.PageResponse;
import com.quanxiaoha.xiaohaairobot.utils.Response;
import lombok.extern.slf4j.Slf4j;
import org.springframework.ai.vectorstore.VectorStore;
import org.springframework.ai.vectorstore.filter.FilterExpressionBuilder;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.multipart.MultipartFile;

import java.io.IOException;
import java.time.LocalDate;
import java.util.List;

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

    /** 问答文件 Mapper */
    private final AiCustomerServiceMdStorageMapper mapper;

    /** 文件落盘仓库 */
    private final MarkdownFileStore fileStore;

    /** 向量库 —— 删文件时要把这个文件的向量一并清掉 */
    private final VectorStore vectorStore;

    /** 事件发布器 —— 上传完成后把「文件已入库」这个事实发出去 */
    private final ApplicationEventPublisher eventPublisher;

    /** 单文件大小上限(字节) */
    private final long maxFileSize;

    public CustomerServiceImpl(AiCustomerServiceMdStorageMapper mapper,
                               MarkdownFileStore fileStore,
                               VectorStore vectorStore,
                               ApplicationEventPublisher eventPublisher,
                               CustomerServiceProperties properties) {
        this.mapper = mapper;
        this.fileStore = fileStore;
        this.vectorStore = vectorStore;
        this.eventPublisher = eventPublisher;
        this.maxFileSize = properties.getMaxFileSize();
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
