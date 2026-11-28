package com.quanxiaoha.xiaohaairobot.controller;

import com.quanxiaoha.xiaohaairobot.config.ChatClientConfig;
import com.quanxiaoha.xiaohaairobot.config.SseProperties;
import com.quanxiaoha.xiaohaairobot.config.ChatModelRouter;
import com.quanxiaoha.xiaohaairobot.config.ChatModelRouter.Resolved;
import com.quanxiaoha.xiaohaairobot.config.ChatRetryProperties;
import com.quanxiaoha.xiaohaairobot.support.ChatContentSupport;
import com.quanxiaoha.xiaohaairobot.support.PromptOptionsSupport;
import com.quanxiaoha.xiaohaairobot.support.PromptSupport;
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
import org.springframework.ai.chat.prompt.ChatOptions;
import org.springframework.ai.chat.prompt.Prompt;
import org.springframework.http.MediaType;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Prompt 说明书 —— 把 Spring AI 的「提示词容器」(一组 Message + 可选 ChatOptions)摊开给调用方看。
 *
 * <p>四个接口:{@code GET /v3/ai/prompt}(只构造不调用)、{@code GET /v3/ai/roles}(MessageType 角色说明)、{@code GET /v3/ai/generate}(同步)、{@code GET /v3/ai/generateStream}(流式);与 {@code /ai/**} 的区别是支持本次请求临时换角色、临时改采样参数。
 * <p><b>事件分流</b>:正文 {@code event: message}、思考链 {@code event: thinking}、错误 {@code event: error};data 是 JSON 信封 {@code {"v":"分片原文"}}。
 */
@RestController
@RequestMapping("/v3/ai")
@Tag(name = "对话 · Prompt 与消息角色", description = "/v3/ai/** —— Prompt 容器结构、动态系统角色、MessageType 角色说明")
public class PromptController {

    /** SSE 超时配置(app.sse.timeout-ms) */
    @Resource
    private SseProperties sseProps;

    /** 重试配置(app.chat-retry.*)—— 厂商挂起这一轮时自动重试 */
    @Resource
    private ChatRetryProperties retryProps;

    private static final Logger log = LoggerFactory.getLogger(PromptController.class);

    /** 模型路由:把 {@code ?model=} 解析成 (provider, 模型 ID),再取到对应的 ChatModel */
    @Resource
    private ChatModelRouter router;


    /**
     * 把 Prompt 的内部结构摊开 —— <b>只构造 Prompt,不调用模型</b>(不烧 token)。
     */
    @GetMapping("/prompt")
    public Map<String, Object> prompt(
            @RequestParam(value = "message", defaultValue = "现在是什么模型") String message,
            @RequestParam(value = "system", defaultValue = "") String system,
            @RequestParam(value = "model", defaultValue = "") String model,
            @RequestParam(value = "temperature", required = false) Double temperature,
            @RequestParam(value = "maxTokens", required = false) Integer maxTokens) {
        Resolved r = router.resolve(model);
        ChatModel chatModel = router.chatModelOf(r);
        Prompt prompt = buildPrompt(chatModel, r, message, system, temperature, maxTokens);

        Map<String, Object> out = new LinkedHashMap<>();
        out.put("provider", r.provider());
        out.put("model", r.model());
        out.put("systemSource", (system == null || system.isBlank()) ? "default" : "request");
        out.put("chatOptions", describeOptions(prompt.getOptions()));
        List<PromptSupport.MessageView> messages = PromptSupport.describe(prompt);
        out.put("messageCount", messages.size());
        out.put("messages", messages);
        return out;
    }

    /**
     * MessageType 四种角色的说明书 —— {@code tool}(工具角色)本项目在 {@code /v2/ai/**} 上已接入
     * ({@code ?tools=datetime,weather}),但这条说明书路径不带工具,这里只作概念说明。
     */
    @GetMapping("/roles")
    public List<PromptSupport.RoleDoc> roles() {
        return PromptSupport.roleCatalog();
    }

    /**
     * 同步对话 —— ChatModel + Prompt 的标准写法。
     */
    @GetMapping("/generate")
    public String generate(
            @RequestParam(value = "message", defaultValue = "现在是什么模型") String message,
            @RequestParam(value = "system", defaultValue = "") String system,
            @RequestParam(value = "model", defaultValue = "") String model,
            @RequestParam(value = "temperature", required = false) Double temperature,
            @RequestParam(value = "maxTokens", required = false) Integer maxTokens) {
        Resolved r = router.resolve(model);
        log.info("[v3-sync] provider={} model={} message='{}'", r.provider(), r.model(), LogSupport.abbr(message));
        ChatModel chatModel = router.chatModelOf(r);

        ChatResponse response = chatModel.call(buildPrompt(chatModel, r, message, system, temperature, maxTokens));
        StreamAnswerLogger.logComplete(response);
        // 正文取 getResults() 的最后一个(Anthropic 非流式下思考 Generation 排在前面);
        // 正文为空(多半是思考链把 max_tokens 吃光了)时 requireAnswer 直接抛异常,
        // 不返回空串 —— 前端拿到空串只会看到一个空气泡。
        String answer = ChatContentSupport.requireAnswer(response);
        return answer;
    }

    /**
     * 流式对话 —— SSE 输出,事件协议与 {@code /ai/**}、{@code /v2/ai/**} 完全一致。
     */
    @GetMapping(value = "/generateStream", produces = MediaType.TEXT_EVENT_STREAM_VALUE)
    public SseEmitter generateStream(
            @RequestParam(value = "message", defaultValue = "现在是什么模型") String message,
            @RequestParam(value = "system", defaultValue = "") String system,
            @RequestParam(value = "model", defaultValue = "") String model,
            @RequestParam(value = "temperature", required = false) Double temperature,
            @RequestParam(value = "maxTokens", required = false) Integer maxTokens) {
        Resolved r = router.resolve(model);
        log.info("[v3-stream] provider={} model={} message='{}'", r.provider(), r.model(), LogSupport.abbr(message));

        ChatModel chatModel = router.chatModelOf(r);
        Prompt prompt = buildPrompt(chatModel, r, message, system, temperature, maxTokens);

        // 整条流的总时限(app.sse.timeout-ms,默认 5 分钟)
        return SseChatSupport.stream(chatModel, prompt, sseProps.getTimeoutMs(),
                retryProps.getPauseTurnAttempts(),
                answer -> {
                    // 本路径无状态,不需要写回记忆
                },
                (reason, attempts) -> log.warn("[v3-stream] 没有正文输出,finishReason={} → {}",
                        reason, ChatContentSupport.emptyAnswerTip(reason, attempts)));
    }

    /**
     * 组装 Prompt —— 系统角色 + 用户角色两条消息,再挂上本次请求想改的 ChatOptions。
     *
     * <p>⚠️ 不能 new 一个空的 ChatOptions 塞进去:{@code AnthropicChatModel} 只认 {@code AnthropicChatOptions},
     * model / max_tokens / 思考预算全丢,请求直接废掉 —— 要从模型自己的默认选项 mutate 一份。
     */
    private Prompt buildPrompt(ChatModel chatModel, Resolved resolved, String message,
                               String system, Double temperature, Integer maxTokens) {
        String systemText = ChatClientConfig.composeSystem(system);
        ChatOptions options = mergeOptions(chatModel, resolved, temperature, maxTokens);
        return new Prompt(List.of(
                new SystemMessage(systemText),
                new UserMessage(message)), options);
    }

    /**
     * 在模型默认选项的基础上,叠加本次请求临时指定的采样参数。
     *
     * <p>实现挪到了 {@link PromptOptionsSupport}({@code /v9/ai/**} 共用同一份),免得「思考预算校验」这种规则在一条路径有、另一条路径没有。
     */
    private ChatOptions mergeOptions(ChatModel chatModel, Resolved resolved,
                                     Double temperature, Integer maxTokens) {
        return PromptOptionsSupport.merge(chatModel, router.thinkingBudgetOf(resolved.provider()),
                temperature, maxTokens);
    }

    /** 把生效中的 ChatOptions 摊成一张表(方便看本次请求到底用了什么参数) */
    private Map<String, Object> describeOptions(ChatOptions options) {
        Map<String, Object> view = new LinkedHashMap<>();
        if (options == null) {
            return view;
        }
        view.put("model", options.getModel());
        view.put("temperature", options.getTemperature());
        view.put("maxTokens", options.getMaxTokens());
        view.put("topP", options.getTopP());
        return view;
    }

}
