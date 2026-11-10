package com.quanxiaoha.xiaohaairobot.controller;

import com.quanxiaoha.xiaohaairobot.config.ChatClientConfig;
import com.quanxiaoha.xiaohaairobot.config.ChatModelRouter;
import com.quanxiaoha.xiaohaairobot.config.ChatModelRouter.Resolved;
import com.quanxiaoha.xiaohaairobot.support.ChatContentSupport;
import com.quanxiaoha.xiaohaairobot.support.SseChatSupport;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.annotation.Resource;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.ai.chat.messages.SystemMessage;
import org.springframework.ai.chat.messages.UserMessage;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.prompt.Prompt;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

/**
 * 多模型统一对话入口。
 *
 * 通过 ?model=xxx 路由到不同 provider 的不同模型：
 * <ol>
 *   <li>不传或空       → app.default-provider 的 default-model</li>
 *   <li>是 provider 名     → 该 provider 的 default-model</li>
 *   <li>是某 provider 的 alias  → 该 provider 的实际模型 ID</li>
 *   <li>都不是       → 走 default-provider,xxx 原样作为 model ID 兜底(动态 build ChatModel)</li>
 * </ol>
 *
 * 调用示例：
 * <ul>
 *   <li>http://localhost:8080/ai/generateStream?message=现在是什么模型        （默认 minimax:M3）</li>
 *   <li>http://localhost:8080/ai/generateStream?message=...&model=m2.7      （切 MiniMax-M2.7）</li>
 *   <li>http://localhost:8080/ai/generateStream?message=...&model=m3.1-flash (深度思考版)</li>
 *   <li>http://localhost:8080/ai/generateStream?message=...&model=minimax    （用 minimax provider 的默认）</li>
 * </ul>
 *
 * <p><b>事件分流约定</b>(前端零改动即可正常工作):
 * <ul>
 *   <li>正文   → {@code event: message},浏览器 {@code EventSource.onmessage} 自动收到,渲染进气泡</li>
 *   <li>思考链 → {@code event: thinking},只有显式 {@code addEventListener('thinking', ...)} 才收得到;
 *       不监听就自动忽略,不会污染气泡</li>
 *   <li>错误   → {@code event: error},模型没吐出正文时(如思考链把 max_tokens 吃光)补发,
 *       data 是中文原因说明;前端 {@code addEventListener('error', ...)} 可选监听</li>
 * </ul>
 *
 * <p><b>data 的格式是 JSON 信封</b>:{@code {"v":"分片原文"}}(见 {@code StreamPayload})。
 * 三种事件的 data 统一是这个格式 —— 与 {@code ChatClientController} 保持一致,
 * 前端 {@code parseChunkPayload} 新旧格式都认。别再往信封外面补前置空格。
 *
 * <p><b>Prompt 是怎么拼的</b>:{@code Prompt} 是个容器,里面装「一组 Message」+「可选的 ChatOptions」。
 * 这里往里放两条消息:{@link SystemMessage}(系统角色:定行为和输出格式) +
 * {@link UserMessage}(用户角色:本轮提问)。想在接口里临时换角色,见 {@code /v3/ai/**}。
 *
 * 注意：
 *   - 默认端口 8080;中文 message 在浏览器/Postman 直接粘贴即可,不用手 URL 编码
 *   - produces 必须是 {@code MediaType.TEXT_EVENT_STREAM_VALUE}(不能带 {@code ;charset=UTF-8} 参数):
 *     浏览器原生 EventSource 固定发 {@code Accept: text/event-stream}(不带参数),
 *     Spring MVC 的 ProducesRequestCondition 用含参数的 equals 语义比较,带参数会匹配失败 → 406
 *   - 加新 alias / 加新 model:y 加一行,Java 不动(ChatModelRegistry 启动期穷举构建)
 *   - 加新协议(Qwen / 智谱 / Doubao / ...) 在 ChatModelRegistry.buildChatModel 加 case
 */
@RestController
@RequestMapping("/ai")
@Tag(name = "对话 · ChatModel 直连", description = "/ai/** —— 直接拿 ChatModel,可读 metadata(深度思考标记等)")
public class ChatController {

    private static final Logger log = LoggerFactory.getLogger(ChatController.class);

    /**
     * 统一的 system prompt,控制输出格式与「不输出思考过程」。
     *
     * <p>直接引用 {@link ChatClientConfig#DEFAULT_SYSTEM}:所有对话路径
     * (/ai/...、/v2/ai/...、/v3/ai/...)必须用完全一致的 prompt,
     * 引用同一个常量就不会出现「改了一处忘了另一处」的漂移。
     */
    private static final String SYSTEM_PROMPT = ChatClientConfig.DEFAULT_SYSTEM;

    /**
     * 模型路由:把 {@code ?model=} 解析成 (provider, 模型 ID),再取到对应的 ChatModel。
     *
     * <p>规则见 {@link ChatModelRouter};{@code /ai/**} 和 {@code /v3/ai/**} 共用同一套规则。
     */
    @Resource
    private ChatModelRouter router;

    /**
     * SSE 整条流的超时(毫秒),来自 {@code app.sse-timeout-ms}。
     *
     * <p>注意这是**总时限**不是空闲时限:模型先思考再吐字,中间可能一两分钟不出 chunk,
     * 超时值太小会把流掐断,前端看到的是「连接错误」而不是内容。
     */
    @Value("${app.sse-timeout-ms:300000}")
    private long sseTimeoutMs;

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
        log.info("[sync] provider={} model={} message='{}'", r.provider(), r.model(), abbr(message));
        ChatModel chatModel = router.chatModelOf(r);
        ChatResponse response = chatModel.call(buildPrompt(message));
        // 正文取 getResults() 的最后一个(Anthropic 非流式下思考 Generation 排在前面)
        String answer = ChatContentSupport.extractAnswer(response);

        // 正文为空 = 思考链把 max_tokens 吃光了(stop_reason=max_tokens)。
        // 这种情况下返回空串前端只能看到空气泡,不如直接报错说清楚。
        if (answer.isBlank()) {
            String reason = ChatContentSupport.extractFinishReason(response);
            log.warn("[sync] 没有正文输出,finishReason={}", reason);
            throw new ResponseStatusException(HttpStatus.INTERNAL_SERVER_ERROR,
                    ChatContentSupport.emptyAnswerTip(reason));
        }
        return answer;
    }

    /**
     * 流式对话:SSE 输出,浏览器 EventSource / 前端 fetch+ReadableStream 都能消费。
     *
     * <p>Spring MVC 原生 SSE 用 {@link SseEmitter},在 webmvc starter 栈上 content-type 协商最稳
     * (比 {@code Flux<String>} 在 servlet 栈上更可靠 —— Flux 在 servlet 栈上 Spring 内部走的是
     * ReactiveTypeHandler,曾出现过 produces 与 Accept 协商失败的 406)。
     */
    @GetMapping(value = "/generateStream", produces = MediaType.TEXT_EVENT_STREAM_VALUE)
    public SseEmitter generateStream(
            @RequestParam(value = "message", defaultValue = "现在是什么模型") String message,
            @RequestParam(value = "model", defaultValue = "") String model) {
        Resolved r = router.resolve(model);
        log.info("[stream] provider={} model={} message='{}'", r.provider(), r.model(), abbr(message));

        // 整条流的总时限(app.sse-timeout-ms,默认 5 分钟)
        SseEmitter emitter = new SseEmitter(sseTimeoutMs);
        ChatModel chatModel = router.chatModelOf(r);

        // 事件分流(正文 / thinking / error)由 SseChatSupport 统一处理,三条路径行为一致
        SseChatSupport.pump(chatModel.stream(buildPrompt(message)), emitter,
                answer -> {
                    // 本路径无状态,不需要写回记忆,正文留在这里只是为了让回调语义统一
                },
                reason -> log.warn("[stream] 没有正文输出,finishReason={} → {}",
                        reason, ChatContentSupport.emptyAnswerTip(reason)));

        return emitter;
    }

    /** 日志里 message 太长容易刷屏,32 字符截断 */
    private static String abbr(String s) {
        if (s == null) return "";
        return s.length() <= 32 ? s : s.substring(0, 32) + "...";
    }
}
