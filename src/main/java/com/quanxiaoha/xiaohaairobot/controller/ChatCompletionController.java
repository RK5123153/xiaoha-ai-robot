package com.quanxiaoha.xiaohaairobot.controller;

import com.quanxiaoha.xiaohaairobot.aspect.ApiOperationLog;
import com.quanxiaoha.xiaohaairobot.model.vo.chat.AiChatReqVO;
import com.quanxiaoha.xiaohaairobot.service.ChatCompletionService;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.annotation.Resource;
import jakarta.validation.Valid;
import org.springframework.http.MediaType;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

/**
 * 流式对话接口 —— {@code POST /chat/completion}。
 *
 * <p>把「各项能力」整合到一个接口里:<b>动态选模型</b>、<b>会话记忆</b>、<b>联网搜索</b>、<b>工具调用</b>。
 *
 * <p><b>为什么是 POST</b>:GET 的参数长度有上限(网关还不一样),用户贴一大段代码就会被截断或 414;
 * 对话接口天生是「长文本进」,POST + JSON 才靠谱。
 *
 * <p><b>事件分流</b>(和项目里其它对话路径完全一致,前端那套解析逻辑可以直接复用):
 * 正文 {@code event: message}、思考链 {@code event: thinking}、错误 {@code event: error};
 * data 是 JSON 信封 {@code {"v":"分片原文"}}(由 {@code StreamPayload} 统一生成)。
 *
 * <p><b>联网搜索的来源</b>:传 {@code networkSearch=true} 时,厂商服务端搜完会把来源(标题 + 链接)
 * 一并带回来,后端在正文之后补一个 {@code event: source},data 是 JSON 数组
 * {@code [{"title":"…","url":"…"}]} —— 前端不监听这个事件也不影响正常对话。
 *
 * <p>⚠️ produces 不能带 {@code ;charset=UTF-8}:浏览器原生 EventSource 固定发不带参数的 Accept,
 * 带参数会匹配失败 → 406。
 */
@RestController
@RequestMapping("/chat")
@Tag(name = "对话 · 流式对话", description = "/chat/** —— POST 入参的 SSE 流式对话(动态模型 + 记忆 + 联网搜索 + 工具)")
public class ChatCompletionController {

    /** 流式对话业务 */
    @Resource
    private ChatCompletionService chatCompletionService;

    /**
     * 流式对话 —— SSE 输出。
     *
     * @param aiChatReqVO 入参(消息 / 会话 ID / 模型名 / 联网搜索 / 温度 / 工具);message 为空会被校验拦下 → 400
     */
    @PostMapping(value = "/completion", produces = MediaType.TEXT_EVENT_STREAM_VALUE)
    @ApiOperationLog(description = "流式对话")
    public SseEmitter completion(@RequestBody @Valid AiChatReqVO aiChatReqVO) {
        return chatCompletionService.complete(aiChatReqVO);
    }
}
