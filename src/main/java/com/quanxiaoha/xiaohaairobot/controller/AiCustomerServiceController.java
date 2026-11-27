package com.quanxiaoha.xiaohaairobot.controller;

import com.quanxiaoha.xiaohaairobot.aspect.ApiOperationLog;
import com.quanxiaoha.xiaohaairobot.model.vo.customer.CustomerChatReqVO;
import com.quanxiaoha.xiaohaairobot.model.vo.customer.RagHitVO;
import com.quanxiaoha.xiaohaairobot.model.vo.customer.MdDeleteReqVO;
import com.quanxiaoha.xiaohaairobot.model.vo.customer.MdFileListReqVO;
import com.quanxiaoha.xiaohaairobot.model.vo.customer.MdFileVO;
import com.quanxiaoha.xiaohaairobot.model.vo.customer.MdRemarkReqVO;
import com.quanxiaoha.xiaohaairobot.model.vo.customer.MdUploadRspVO;
import com.quanxiaoha.xiaohaairobot.service.CustomerChatService;
import com.quanxiaoha.xiaohaairobot.service.CustomerService;
import com.quanxiaoha.xiaohaairobot.service.RagService;
import com.quanxiaoha.xiaohaairobot.utils.PageResponse;
import com.quanxiaoha.xiaohaairobot.utils.Response;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.annotation.Resource;
import jakarta.validation.Valid;

import java.util.List;
import org.springframework.http.MediaType;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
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

    /**
     * 上传 Markdown 问答文件。
     *
     * <p><b>表单提交</b>({@code multipart/form-data}),文件字段名是 {@code file}。
     *
     * <p>⚠️ <b>上传接口只落库,不做向量化</b>:切分 + 调 embedding 接口耗时是秒级到分钟级,
     * 放在同步请求里 HTTP 早超时了。落库时状态记「待处理」,后台轮询线程之后来领。
     *
     * @param file 上传的 {@code .md} 文件
     * @return 刚落库那条记录的信息(前端拿 id 去查处理状态)
     */
    @PostMapping(value = "/md/upload", consumes = MediaType.MULTIPART_FORM_DATA_VALUE)
    @Operation(summary = "上传 Markdown 问答文件", description = "表单提交,字段名 file;只落库,向量化是异步的")
    @ApiOperationLog(description = "上传 Markdown 问答文件")
    public Response<MdUploadRspVO> uploadMarkdownFile(
            @RequestPart(value = "file", required = false) MultipartFile file) {
        return customerService.uploadMarkdownFile(file);
    }

    /**
     * 文件管理列表 —— 分页查。
     *
     * <p>返回的每条都带处理状态(待处理/向量化中/已完成/失败),
     * 前端不用再单独查一次状态接口。
     *
     * <p><b>响应形状</b>(和聊天那套游标分页一致 —— {@code data} 是本页的数组,
     * 翻页信息在信封层):
     * <pre>
     * { "success": true, "data": [ ...本页文件... ],
     *   "total": 42, "size": 10, "current": 1, "pages": 5 }
     * </pre>
     * 前端拿 {@code pages} 直接渲染翻页条,不用自己拿 total 除。
     *
     * @param req 查询条件(知识库 / 状态 / 页码);可以不传
     * @return 一页文件 + 翻页信息
     */
    @PostMapping("/md/list")
    @Operation(summary = "查询问答文件列表", description = "页码分页;data 是本页数组,total/size/current/pages 在信封层")
    @ApiOperationLog(description = "查询问答文件列表")
    public PageResponse<MdFileVO> listFiles(
            @RequestBody(required = false) @Valid MdFileListReqVO req) {
        return customerService.listFiles(req);
    }

    /**
     * 改备注 —— 运营给文件加个说明。
     *
     * <p>⚠️ <b>两个路径都留着</b>:{@code /md/remark} 是本项目自己的命名,
     * {@code /md/update} 是教程里的路径(教程那版的入参 VO 叫 {@code UpdateMarkdownFileReqVO},
     * 本项目对应的是 {@link MdRemarkReqVO},字段同样是 {@code id + remark})。两个路径指向同一个方法 —— 教程的接口定义不用改,
     * 本项目的命名也不用为了兼容而改掉。
     *
     * @param req 文件 ID + 新备注
     * @return true = 改到了
     */
    @PostMapping({"/md/remark", "/md/update"})
    @Operation(summary = "修改问答文件备注", description = "只改 remark 一列")
    @ApiOperationLog(description = "修改问答文件备注")
    public Response<Boolean> updateRemark(@RequestBody @Valid MdRemarkReqVO req) {
        return customerService.updateRemark(req);
    }

    /**
     * 删除问答文件 —— 文件行、磁盘上的文件、这个文件下的向量一起清掉。
     *
     * <p>⚠️ <b>「待处理」「向量化中」的文件删不掉</b>(返回业务异常码 20010):
     * 异步线程可能正拿着它干活,删了只会让那次向量化白跑。
     * 等它变成「已完成」或「失败」再来删。
     *
     * @param req 文件 ID
     * @return true = 删掉了
     */
    @PostMapping("/md/delete")
    @Operation(summary = "删除问答文件", description = "物理删除:文件 + 磁盘文件 + 向量;处理中的文件不允许删除")
    @ApiOperationLog(description = "删除问答文件")
    public Response<Boolean> deleteFile(@RequestBody @Valid MdDeleteReqVO req) {
        return customerService.deleteFile(req);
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
     * <p>⚠️ <b>两个路径都留着</b>:{@code /chat} 是本项目自己的命名,
     * {@code /chat/completion} 是教程里的路径 —— 入参字段名也一样认
     * (教程叫 {@code message},本项目叫 {@code question},两个都收,见
     * {@link CustomerChatReqVO})。
     *
     * @param req 提问
     * @return SSE 流
     */
    @PostMapping(value = {"/chat", "/chat/completion"}, produces = MediaType.TEXT_EVENT_STREAM_VALUE)
    @Operation(summary = "AI 客服问答", description = "检索知识库后作答,SSE 流式返回")
    @ApiOperationLog(description = "AI 客服问答")
    public SseEmitter chat(@RequestBody @Valid CustomerChatReqVO req) {
        return customerChatService.chat(req);
    }
}
