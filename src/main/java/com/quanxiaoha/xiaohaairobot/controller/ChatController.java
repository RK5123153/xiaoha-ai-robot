package com.quanxiaoha.xiaohaairobot.controller;

import com.quanxiaoha.xiaohaairobot.config.ChatClientConfig;
import com.quanxiaoha.xiaohaairobot.config.SseProperties;
import com.quanxiaoha.xiaohaairobot.config.ChatModelRouter;
import com.quanxiaoha.xiaohaairobot.config.ChatModelRouter.Resolved;
import com.quanxiaoha.xiaohaairobot.config.ChatRetryProperties;
import com.quanxiaoha.xiaohaairobot.support.ChatContentSupport;
import com.quanxiaoha.xiaohaairobot.support.SseChatSupport;
import com.quanxiaoha.xiaohaairobot.support.StreamAnswerLogger;
import com.quanxiaoha.xiaohaairobot.support.LogSupport;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.annotation.Resource;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.ai.chat.messages.SystemMessage;
import org.springframework.ai.chat.messages.UserMessage;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.prompt.Prompt;
import org.springframework.http.MediaType;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

/**
 * 多模型统一对话入口 —— 通过 {@code ?model=} 路由到不同 provider 的模型(规则见 {@link ChatModelRouter})。
 *
 * <p><b>事件分流</b>:正文 {@code event: message}、思考链 {@code event: thinking}、错误 {@code event: error};data 统一是 JSON 信封 {@code {"v":"分片原文"}},与 {@code ChatClientController} 保持一致。
 * ⚠️ produces 不能带 {@code ;charset=UTF-8}:浏览器原生 EventSource 固定发不带参数的 Accept,带参数会匹配失败 → 406。
 */
@RestController
@RequestMapping("/ai")
@Tag(name = "对话 · ChatModel 直连", description = "/ai/** —— 直接拿 ChatModel,可读 metadata(深度思考标记等)")
public class ChatController {

    /** SSE 超时配置(app.sse.timeout-ms) */
    @Resource
    private SseProperties sseProps;

    /** 重试配置(app.chat-retry.*)—— 厂商挂起这一轮时自动重试 */
    @Resource
    private ChatRetryProperties retryProps;

    private static final Logger log = LoggerFactory.getLogger(ChatController.class);

    /**
     * 统一的 system prompt,控制输出格式与「不输出思考过程」——
     * 直接引用 {@link ChatClientConfig#DEFAULT_SYSTEM},所有对话路径共用同一份,避免改了一处忘了另一处。
     */
    private static final String SYSTEM_PROMPT = ChatClientConfig.DEFAULT_SYSTEM;

    /**
     * 模型路由:把 {@code ?model=} 解析成 (provider, 模型 ID),再取到对应的 ChatModel;
     * {@code /ai/**} 和 {@code /v3/ai/**} 共用同一套规则。
     */
    @Resource
    private ChatModelRouter router;


    /** 构造带 system 角色设定的 Prompt */
    private Prompt buildPrompt(String message) {
        return new Prompt(
                new SystemMessage(SYSTEM_PROMPT),
                new UserMessage(message));
    }

    /** 普通对话:一次性返回结果 */
    @GetMapping("/generate")
    public String generate(
            @RequestParam(value = "message", defaultValue = "现在是什么模型") String message,
            @RequestParam(value = "model", defaultValue = "") String model) {
        Resolved r = router.resolve(model);
        log.info("[sync] provider={} model={} message='{}'", r.provider(), r.model(), LogSupport.abbr(message));
        ChatModel chatModel = router.chatModelOf(r);
        ChatResponse response = chatModel.call(buildPrompt(message));
        StreamAnswerLogger.logComplete(response);
        // 正文取 getResults() 的最后一个(Anthropic 非流式下思考 Generation 排在前面);
        // 正文为空(多半是思考链把 max_tokens 吃光了)时 requireAnswer 直接抛异常,
        // 不返回空串 —— 前端拿到空串只会看到一个空气泡。
        String answer = ChatContentSupport.requireAnswer(response);
        return answer;
    }

    /**
     * 流式对话:SSE 输出,浏览器 EventSource / 前端 fetch+ReadableStream 都能消费。
     *
     * <p>用原生 {@link SseEmitter}:servlet 栈上 {@code Flux<String>} 走 ReactiveTypeHandler,曾出现 produces 与 Accept 协商失败的 406。
     */
    @GetMapping(value = "/generateStream", produces = MediaType.TEXT_EVENT_STREAM_VALUE)
    public SseEmitter generateStream(
            @RequestParam(value = "message", defaultValue = "现在是什么模型") String message,
            @RequestParam(value = "model", defaultValue = "") String model) {
        Resolved r = router.resolve(model);
        log.info("[stream] provider={} model={} message='{}'", r.provider(), r.model(), LogSupport.abbr(message));

        // 整条流的总时限(app.sse.timeout-ms,默认 5 分钟)
        ChatModel chatModel = router.chatModelOf(r);

        // 事件分流(正文 / thinking / error)由 SseChatSupport 统一处理,三条路径行为一致
        return SseChatSupport.stream(chatModel, buildPrompt(message), sseProps.getTimeoutMs(),
                retryProps.getPauseTurnAttempts(),
                answer -> {
                    // 本路径无状态,不需要写回记忆,正文留在这里只是为了让回调语义统一
                },
                (reason, attempts) -> log.warn("[stream] 没有正文输出,finishReason={} 试了 {} 次 → {}",
                        reason, attempts, ChatContentSupport.emptyAnswerTip(reason, attempts)));
    }

}
