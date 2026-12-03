package com.quanxiaoha.xiaohaairobot.controller;

import com.quanxiaoha.xiaohaairobot.aspect.ApiOperationLog;
import com.quanxiaoha.xiaohaairobot.model.vo.customer.CheckFileReqVO;
import com.quanxiaoha.xiaohaairobot.model.vo.customer.CheckFileRspVO;
import com.quanxiaoha.xiaohaairobot.model.vo.customer.ChunkUploadReqVO;
import com.quanxiaoha.xiaohaairobot.model.vo.customer.ChunkUploadRspVO;
import com.quanxiaoha.xiaohaairobot.model.vo.customer.CustomerChatReqVO;
import com.quanxiaoha.xiaohaairobot.model.vo.customer.MergeFileReqVO;
import com.quanxiaoha.xiaohaairobot.model.vo.customer.MergeFileRspVO;
import com.quanxiaoha.xiaohaairobot.model.vo.customer.RagHitVO;
import com.quanxiaoha.xiaohaairobot.model.vo.customer.KnowledgeBaseVO;
import com.quanxiaoha.xiaohaairobot.model.vo.customer.MdDeleteReqVO;
import com.quanxiaoha.xiaohaairobot.model.vo.customer.MdFileListReqVO;
import com.quanxiaoha.xiaohaairobot.model.vo.customer.MdFileVO;
import com.quanxiaoha.xiaohaairobot.model.vo.customer.MdRemarkReqVO;
import com.quanxiaoha.xiaohaairobot.model.vo.customer.MdReVectorizeReqVO;
import com.quanxiaoha.xiaohaairobot.model.vo.customer.MdUploadRspVO;
import com.quanxiaoha.xiaohaairobot.model.vo.customer.UploadDeleteReqVO;
import com.quanxiaoha.xiaohaairobot.service.CustomerChatService;
import com.quanxiaoha.xiaohaairobot.service.CustomerService;
import com.quanxiaoha.xiaohaairobot.service.KnowledgeBaseService;
import com.quanxiaoha.xiaohaairobot.service.RagService;
import com.quanxiaoha.xiaohaairobot.utils.PageResponse;
import com.quanxiaoha.xiaohaairobot.utils.Response;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.annotation.Resource;
import jakarta.validation.Valid;

import java.util.List;
import org.springframework.http.MediaType;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RequestPart;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;
import org.springframework.web.multipart.MultipartFile;

/**
 * AI 智能客服控制器 —— 知识库问答文件的上传与管理。
 *
 * <p>⚠️ <b>这一组接口和 {@code /v13/**} 不是一个版本线</b>:{@code /v13/**} 是本项目自己
 * 加的「会话 / 模型清单」那套统一响应接口,这里沿用课程里约定的 {@code /customer-service/**} 路径,
 * 响应信封同样是 {@link Response}。
 */
@RestController
@RequestMapping("/customer-service")
@Tag(name = "AI 智能客服", description = "/customer-service/** —— 知识库问答文件的上传与管理")
public class AiCustomerServiceController {

    /** AI 客服业务(文件上传与管理) */
    @Resource
    private CustomerService customerService;

    /** 知识库检索 */
    @Resource
    private RagService ragService;

    /** AI 客服问答(检索 + 调模型) */
    @Resource
    private CustomerChatService customerChatService;

    /** 知识库清单(前端下拉框的选项) */
    @Resource
    private KnowledgeBaseService knowledgeBaseService;

    /**
     * 知识库清单 —— 前端下拉框的选项从这儿来。
     *
     * <p>⚠️ <b>前端不要硬编码知识库 ID</b>(「1 是星球、2 是商城」那种):
     * 库里加一行知识库,前端不用改代码 —— 选项是后端给的。
     *
     * <p>⚠️ <b>只返回启用中的</b>:停用的知识库不出现在下拉框里
     * (但它名下的文件还在,按 ID 直接查还是查得到 —— 那是给排查用的)。
     *
     * @return 启用中的知识库
     */
    @GetMapping("/knowledge-base/list")
    @Operation(summary = "知识库清单", description = "启用中的知识库;前端下拉框的选项从这儿来")
    @ApiOperationLog(description = "知识库清单")
    public Response<List<KnowledgeBaseVO>> listKnowledgeBases() {
        return Response.success(knowledgeBaseService.listEnabled());
    }

    /**
     * 上传知识库问答文件。
     *
     * <p><b>表单提交</b>({@code multipart/form-data}),文件字段名是 {@code file}。
     *
     * <p><b>支持的格式</b>:Markdown({@code .md} / {@code .markdown})、
     * PDF({@code .pdf})、Word({@code .doc} / {@code .docx})、TXT({@code .txt})。
     *
     * <p>⚠️ <b>上传接口只落库,不做向量化</b>:切分 + 调 embedding 接口耗时是秒级到分钟级,
     * 放在同步请求里 HTTP 早超时了。落库时状态记「待处理」,后台轮询线程之后来领。
     *
     * <p>⚠️ <b>路径还叫 {@code /md/upload}</b>:那是「只支持 Markdown」时代定的,
     *    改路径就是改接口契约(前端、Apifox 里都指着它)——
     *    <b>一个接口只留一个路径</b>,与其留两条,不如原样保留、把说明写在文档里。
     *
     * @param file 上传的问答文件
     * @param kbId 所属知识库 ID;可以不传(默认知识库)
     * @return 刚落库那条记录的信息(前端拿 id 去查处理状态)
     */
    @PostMapping(value = "/md/upload", consumes = MediaType.MULTIPART_FORM_DATA_VALUE)
    @Operation(summary = "上传问答文件", description = "表单提交,字段名 file;支持 Markdown/PDF/Word/TXT;只落库,向量化是异步的")
    @ApiOperationLog(description = "上传问答文件")
    public Response<MdUploadRspVO> uploadFile(
            @RequestPart(value = "file", required = false) MultipartFile file,
            @RequestParam(value = "kbId", required = false) Long kbId) {
        return customerService.uploadFile(file, kbId);
    }

    /**
     * 文件检查 —— 秒传 / 断点续传的前置查询。
     *
     * <p>前端把大文件切片之前,先拿文件 MD5 来问一句「这个内容是不是已经传过了」:
     * <ul>
     *   <li>{@code needUpload=false} → 秒传,一个字节都不用传;</li>
     *   <li>{@code needUpload=true} 且 {@code uploadedChunks} 非空 → 断点续传,只补传缺的那几片;</li>
     *   <li>{@code needUpload=true} 且 {@code uploadedChunks} 为空 → 从头传。</li>
     * </ul>
     *
     * <p>⚠️ <b>只读接口</b>:不建会话、不写库(建会话是「分片上传」接口的事)。
     *
     * @param req 文件 MD5(+ 知识库)
     * @return 要不要传、已经传了哪几片
     */
    @PostMapping("/file/check")
    @Operation(summary = "文件检查（秒传/断点续传）", description = "按文件 MD5 判断:已入库=秒传,会话还在=断点续传(返回已上传分片序号)")
    @ApiOperationLog(description = "文件检查（秒传）")
    public Response<CheckFileRspVO> checkFile(@RequestBody @Valid CheckFileReqVO req) {
        return customerService.checkFile(req);
    }

    /**
     * 分片上传 —— 传一片文件。
     *
     * <p><b>表单提交</b>({@code multipart/form-data}):文件字段名是 {@code file},
     * 其余元信息也是表单字段({@code fileMd5} / {@code chunkNumber} / {@code totalChunks} /
     * {@code fileSize} / {@code chunkSize} / {@code fileName} / {@code kbId})。
     *
     * <p>⚠️ <b>分片可以并行传</b>:后端不指望它们按顺序到达,合并时会按分片序号排好序再拼。
     * 同一批分片共用一个 {@code fileMd5} + {@code kbId} —— 后端靠这两个定位到同一次上传。
     *
     * <p>⚠️ <b>分片序号从 0 开始</b>:和前端切片的下标一致,差一位就会拼出坏文件。
     *
     * <p>⚠️ <b>路径为什么叫 {@code upload-chunk}</b>:这一组接口的路径都是
     * 「<b>动词</b>(+ 宾语)」—— {@code /md/upload}、{@code /file/list}、{@code /file/check}、
     * {@code /file/merge-chunk}。光秃秃一个 {@code /file/chunk} 是整个客服接口里
     * 唯一一个「动作位上放名词」的,读起来像「取一个分片」而不是「传一个分片」。
     * <b>一个接口只留一个路径</b>:接口文档里出现两条一模一样的路径,
     * 用的人不知道该用哪条,文档也凭空多出一倍条目。
     *
     * @param file        这一片的二进制内容
     * @param fileMd5     文件 MD5(32 位十六进制)
     * @param chunkNumber 分片序号(从 0 开始)
     * @param totalChunks 总分片数
     * @param fileSize    整个文件的大小(字节)
     * @param chunkSize   每个分片的大小(字节)
     * @param fileName    原始文件名(比如「常见问题.md」)
     * @param kbId        所属知识库 ID;可以不传(默认知识库)
     * @return 会话 ID + 当前进度(已传几片 / 共几片)
     */
    @PostMapping(value = "/file/upload-chunk", consumes = MediaType.MULTIPART_FORM_DATA_VALUE)
    @Operation(summary = "分片上传", description = "multipart 表单:file=分片内容,其余是元信息;分片序号从 0 开始")
    @ApiOperationLog(description = "分片上传")
    public Response<ChunkUploadRspVO> uploadChunk(
            @RequestPart(value = "file", required = false) MultipartFile file,
            @RequestParam(value = "fileMd5", required = false) String fileMd5,
            @RequestParam(value = "chunkNumber", required = false) Integer chunkNumber,
            @RequestParam(value = "totalChunks", required = false) Integer totalChunks,
            @RequestParam(value = "fileSize", required = false) Long fileSize,
            @RequestParam(value = "chunkSize", required = false) Long chunkSize,
            @RequestParam(value = "fileName", required = false) String fileName,
            @RequestParam(value = "kbId", required = false) Long kbId) {
        ChunkUploadReqVO req = ChunkUploadReqVO.builder()
                .fileMd5(fileMd5)
                .chunkNumber(chunkNumber)
                .totalChunks(totalChunks)
                .fileSize(fileSize)
                .chunkSize(chunkSize)
                .fileName(fileName)
                .kbId(kbId)
                .build();
        return customerService.uploadChunk(req, file);
    }

    /**
     * 分片合并 —— 把传齐的分片拼成一个完整的文件,登记进知识库。
     *
     * <p>⚠️ <b>幂等</b>:同一个文件合并两次,第二次直接返回第一次的结果 ——
     * 前端重试、用户手滑点两下,都不该拼出两个文件、向量化两遍。
     *
     * <p>⚠️ <b>合并后会校验 MD5 和文件大小</b>:和前端一开始给的值对不上,
     * 说明分片传漏了或传错了 —— 直接报错,别把一份残缺的文件塞进知识库。
     *
     * <p>⚠️ <b>路径为什么叫 {@code merge-chunk}</b>:和 {@code /file/upload-chunk} 一对 ——
     * 「动词 + 宾语」,两个分片接口读起来是一套(传一片 / 合并片)。
     * <b>一个接口只留一个路径</b>(理由同 {@code /file/upload-chunk} 的说明)。
     *
     * @param req 文件 MD5(+ 知识库)
     * @return 合并后的知识库文件信息
     */
    @PostMapping("/file/merge-chunk")
    @Operation(summary = "分片合并", description = "把传齐的分片拼成完整文件并登记进知识库;幂等;会校验 MD5")
    @ApiOperationLog(description = "分片合并")
    public Response<MergeFileRspVO> mergeFile(@RequestBody @Valid MergeFileReqVO req) {
        return customerService.mergeFile(req);
    }

    /**
     * 文件管理列表 —— 分页查。
     *
     * <p>返回的每条都带处理状态(上传中/待处理/向量化中/已完成/失败),
     * 前端不用再单独查一次状态接口。
     *
     * <p>⚠️ <b>列表里有两种行</b>:已经进了知识库的文件,和<b>还没合并完的上传会话</b>
     * (大文件传到一半断了 —— 分片还躺在磁盘上,用户得看得见它、才可能删掉它)。
     * 靠 {@code recordType} 区分({@code file} / {@code upload})。
     *
     * <p><b>响应形状</b>(和聊天那套游标分页一致 —— {@code data} 是本页的数组,
     * 翻页信息在信封层):
     * <pre>
     * { "success": true, "data": [ ...本页文件... ],
     *   "total": 42, "size": 10, "current": 1, "pages": 5 }
     * </pre>
     * 前端拿 {@code pages} 直接渲染翻页条,不用自己拿 total 除。
     *
     * <p>⚠️ <b>路径为什么统一成 {@code /file/list}</b>:大文件分片上传那套接口
     * ({@code /file/check}、{@code /file/upload-chunk}、{@code /file/merge-chunk})
     * 都是 {@code /file} 打头,这几个管理接口也归到同一个前缀下 ——
     * 一个前缀管「文件」,不用在 {@code /md} 和 {@code /file} 之间猜。
     * <b>一个接口只留一个路径</b>(理由同 {@code /file/upload-chunk} 的说明)。
     *
     * @param req 查询条件(知识库 / 状态 / 页码);可以不传
     * @return 一页文件 + 翻页信息
     */
    @PostMapping("/file/list")
    @Operation(summary = "查询问答文件列表", description = "页码分页;data 是本页数组,total/size/current/pages 在信封层")
    @ApiOperationLog(description = "查询问答文件列表")
    public PageResponse<MdFileVO> listFiles(
            @RequestBody(required = false) @Valid MdFileListReqVO req) {
        return customerService.listFiles(req);
    }

    /**
     * 改备注 —— 运营给文件加个说明。
     *
     * <p>⚠️ <b>路径为什么叫 {@code /file/remark},不叫 {@code /file/update}</b>:
     * 这个接口<b>只改 remark 那一列</b>,文件内容是不可改的(要换内容只能删了重传,
     * 还得重新切分 + 向量化)。叫 {@code update} 会让人以为能改文件本身 ——
     * 接口名比教程里的宽,就是在**承诺一件它做不到的事**。
     * <b>一个接口只留一个路径</b>(理由同 {@code /file/upload-chunk} 的说明)。
     *
     * @param req 文件 ID + 新备注
     * @return true = 改到了
     */
    @PostMapping("/file/remark")
    @Operation(summary = "修改问答文件备注", description = "只改 remark 一列")
    @ApiOperationLog(description = "修改问答文件备注")
    public Response<Boolean> updateRemark(@RequestBody @Valid MdRemarkReqVO req) {
        return customerService.updateRemark(req);
    }

    /**
     * 重新切分 + 重新向量化 —— 按<b>当前的</b>切分参数把这个文件重来一遍。
     *
     * <p>⚠️ <b>什么时候需要它</b>:改了 {@code app.customer-service.vectorize.*}
     * (块大小、重叠、切分开关)之后,配置只影响<b>之后</b>上传的文件 ——
     * 已经入库的那些,向量还是按老参数切出来的。想让新参数落到它们身上,
     * 要么走这个接口,要么把文件删了重传(后者要把整条上传流程重走一遍)。
     *
     * <p>⚠️ <b>「待处理」「向量化中」的文件会拒绝</b>(业务异常码 20018):
     * 异步线程正拿着它干活,再排一次队就是让它被处理两遍。
     *
     * <p>⚠️ <b>接口立刻返回,切分和向量化是异步的</b>:状态会从「已完成」
     * 变成「待处理」→「向量化中」→「已完成」,前端照常轮询文件列表就行。
     *
     * @param req 文件 ID
     * @return true = 已经重新排队了
     */
    @PostMapping("/file/re-vectorize")
    @Operation(summary = "重新切分并向量化", description = "按当前切分参数重新切分 + 向量化;改了切分配置后用它把新参数落到已有文件上;异步执行")
    @ApiOperationLog(description = "重新切分并向量化")
    public Response<Boolean> reVectorize(@RequestBody @Valid MdReVectorizeReqVO req) {
        return customerService.reVectorize(req);
    }

    /**
     * 删除问答文件 —— 文件行、磁盘上的文件、这个文件下的向量一起清掉。
     *
     * <p>⚠️ <b>「待处理」「向量化中」的文件删不掉</b>(返回业务异常码 20010):
     * 异步线程可能正拿着它干活,删了只会让那次向量化白跑。
     * 等它变成「已完成」或「失败」再来删。
     *
     * <p>⚠️ <b>连同这次上传留下的分片一起清</b>:分片目录和分片记录都不该在文件删了之后还留着。
     *
     * @param req 文件 ID
     * @return true = 删掉了
     */
    @PostMapping("/file/delete")
    @Operation(summary = "删除问答文件", description = "物理删除:文件 + 磁盘文件 + 向量;处理中的文件不允许删除")
    @ApiOperationLog(description = "删除问答文件")
    public Response<Boolean> deleteFile(@RequestBody @Valid MdDeleteReqVO req) {
        return customerService.deleteFile(req);
    }

    /**
     * 删除上传会话 —— <b>还没合并进知识库的那次上传</b>(大文件传到一半被中断了)。
     *
     * <p>⚠️ <b>为什么要单独给一个接口</b>:这种会话在知识库文件表里<b>根本没有记录</b>
     * (文件还没合并进去),但它实打实占着两样东西:
     * <ul>
     *   <li>唯一索引 {@code uk_file_storage_active_md5} 的坑位 —— 它不倒,
     *       同一份文件在它过期前就<b>传不上去</b>;</li>
     *   <li>磁盘上的分片文件和 {@code t_file_chunk_info} 里的分片记录。</li>
     * </ul>
     * 删掉它,坑位让出来,碎片一并清干净 —— 用户下一次传同一份文件就能从头传。
     *
     * <p>⚠️ <b>已经合并进知识库的会话不走这条路</b>(返回业务异常码 20017):
     * 那种会话的内容已经是知识库文件了,要删得走 {@code /file/delete}。
     *
     * @param req 上传会话 ID
     * @return true = 删掉了
     */
    @PostMapping("/file/delete-upload")
    @Operation(summary = "删除上传会话", description = "删掉没合并完的上传:会话行 + 分片记录 + 磁盘上的分片目录")
    @ApiOperationLog(description = "删除上传会话")
    public Response<Boolean> deleteUpload(@RequestBody @Valid UploadDeleteReqVO req) {
        return customerService.deleteUpload(req);
    }

    /**
     * 知识库检索 —— 只查,不回答。
     *
     * <p>给「猜你想问」这类推荐位用,也方便排查「为什么没检索到」。
     *
     * @param req 问题 / 知识库 / 条数
     * @return 命中的知识块(最近的在前)
     */
    @PostMapping("/md/search")
    @Operation(summary = "检索知识库", description = "只做向量检索,不调用大模型")
    @ApiOperationLog(description = "检索知识库")
    public Response<List<RagHitVO>> search(@RequestBody @Valid CustomerChatReqVO req) {
        return Response.success(ragService.search(req.getQuestion(), req.getKbId(),
                (req.getTopK() == null) ? 0 : req.getTopK()));
    }

    /**
     * AI 客服问答 —— 检索知识库 + 用检索结果问大模型,SSE 流式返回。
     *
     * <p>事件协议和项目里其它对话接口一致:正文 {@code event: message}、
     * 思考链 {@code event: thinking}、错误 {@code event: error}。
     *
     * <p>⚠️ <b>路径为什么是 {@code /chat},不带 {@code /completion}</b>:
     * 客服问答是<b>无状态</b>的 —— 每一问独立检索、独立作答,不接聊天记忆、
     * 没有「一个会话」可以被「续写」,也就没有 completion(补全)可言。
     * 主聊天那条 {@code /chat/completion} 是有会话、有上下文的,那边叫 completion 没问题。
     * <b>一个接口只留一个路径</b>(理由同 {@code /file/upload-chunk} 的说明)。
     *
     * <p>⚠️ <b>入参字段名也认教程的 {@code message}</b>:本项目叫 {@code question}
     * (和 {@code /md/search} 一个口径),两个名字映射到同一个字段(见 {@link CustomerChatReqVO})。
     *
     * @param req 提问
     * @return SSE 流
     */
    @PostMapping(value = "/chat", produces = MediaType.TEXT_EVENT_STREAM_VALUE)
    @Operation(summary = "AI 客服问答", description = "检索知识库后作答,SSE 流式返回")
    @ApiOperationLog(description = "AI 客服问答")
    public SseEmitter chat(@RequestBody @Valid CustomerChatReqVO req) {
        return customerChatService.chat(req);
    }
}
