package com.quanxiaoha.xiaohaairobot.controller;

import com.quanxiaoha.xiaohaairobot.config.ChatClientConfig;
import com.quanxiaoha.xiaohaairobot.config.ChatModelRouter;
import com.quanxiaoha.xiaohaairobot.config.ChatModelRouter.Resolved;
import com.quanxiaoha.xiaohaairobot.support.ChatContentSupport;
import com.quanxiaoha.xiaohaairobot.support.PromptSupport;
import com.quanxiaoha.xiaohaairobot.support.SseChatSupport;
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
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Prompt 说明书 —— 把 Spring AI 的「提示词容器」摊开给调用方看。
 *
 * <p><b>Prompt 是什么</b>:一个容器,装着「一组 Message 消息对象」+「可选的 ChatOptions 请求配置」。
 * 组装好直接扔给 {@code ChatModel.call(prompt)} 或 {@code ChatModel.stream(prompt)}。
 *
 * <p><b>Message 是什么</b>:一条带角色的消息,角色由 {@code MessageType} 决定:
 * <ul>
 *   <li>{@code system}    —— 系统角色:定身份、行为和输出格式(「扮演客服」「只输出结论」)</li>
 *   <li>{@code user}      —— 用户角色:本轮的提问,构成 AI 回答的依据</li>
 *   <li>{@code assistant} —— 助手角色:AI 上一轮的回复,带上它多轮对话才连贯</li>
 *   <li>{@code tool}      —— 工具角色:外部工具(天气、数据库)的调用结果回填</li>
 * </ul>
 *
 * <p><b>本类提供的四个接口</b>:
 * <ul>
 *   <li>{@code GET /v3/ai/prompt} —— <b>只构造不调用</b>,把 Prompt 的内部结构原样返回:
 *       每条消息的位置 / 角色 / 类型 / 文本,以及本次生效的 ChatOptions。用来回答
 *       「我这次到底给模型喂了些什么」。</li>
 *   <li>{@code GET /v3/ai/roles} —— MessageType 四种角色的说明书。</li>
 *   <li>{@code GET /v3/ai/generate} —— ChatModel + Prompt 的同步对话:
 *       {@code new SystemMessage(...) + new UserMessage(...) → new Prompt(...)}。</li>
 *   <li>{@code GET /v3/ai/generateStream} —— 同上,流式输出(SSE)。</li>
 * </ul>
 *
 * <p><b>和 /ai/** 的区别</b>:
 * <ul>
 *   <li>{@code /ai/**}:多模型路由为主({@code ?model=}),系统角色固定用全局默认</li>
 *   <li>{@code /v3/ai/**}:Prompt 的结构为主 —— 支持「本次请求临时换角色」({@code ?system=})
 *       和「本次请求临时改采样参数」({@code ?temperature=} / {@code ?maxTokens=})</li>
 * </ul>
 * 两条路径的模型路由规则完全一致(共用 {@link ChatModelRouter})。
 *
 * <p><b>事件分流约定</b>(和另外两条路径一致,前端零改动):
 * <ul>
 *   <li>正文   → {@code event: message}</li>
 *   <li>思考链 → {@code event: thinking}</li>
 *   <li>错误   → {@code event: error}(模型没吐出正文时补发)</li>
 * </ul>
 * data 是 JSON 信封:{@code {"v":"分片原文"}}。
 *
 * 调用示例:
 * <ul>
 *   <li>http://localhost:8080/v3/ai/prompt?message=你好</li>
 *   <li>http://localhost:8080/v3/ai/prompt?message=你好&amp;system=请你扮演一名客服人员</li>
 *   <li>http://localhost:8080/v3/ai/roles</li>
 *   <li>http://localhost:8080/v3/ai/generate?message=用 Java 写个单例模式&amp;system=请你扮演一名客服人员</li>
 *   <li>http://localhost:8080/v3/ai/generateStream?message=你好&amp;temperature=0.2&amp;maxTokens=2048</li>
 * </ul>
 */
@RestController
@RequestMapping("/v3/ai")
@Tag(name = "对话 · Prompt 与消息角色", description = "/v3/ai/** —— Prompt 容器结构、动态系统角色、MessageType 角色说明")
public class PromptController {

    private static final Logger log = LoggerFactory.getLogger(PromptController.class);

    /** 模型路由:把 {@code ?model=} 解析成 (provider, 模型 ID),再取到对应的 ChatModel */
    @Resource
    private ChatModelRouter router;

    /**
     * SSE 整条流的超时(毫秒),来自 {@code app.sse-timeout-ms}。
     *
     * <p>注意这是**总时限**不是空闲时限:模型先思考再吐字,中间可能一两分钟不出 chunk。
     */
    @Value("${app.sse-timeout-ms:300000}")
    private long sseTimeoutMs;

    /**
     * 把 Prompt 的内部结构摊开 —— <b>只构造 Prompt,不调用模型</b>(不烧 token)。
     *
     * <p>返回示例:
     * <pre>
     * {
     *   "provider": "minimax",
     *   "model": "M3",
     *   "systemSource": "request",          // default = 用的全局默认身份;request = 本次请求指定的
     *   "chatOptions": {"model": "M3", "temperature": 0.7, "maxTokens": 4096},
     *   "messageCount": 2,
     *   "messages": [
     *     {"index": 0, "role": "system", "messageType": "SYSTEM", "content": "..."},
     *     {"index": 1, "role": "user",   "messageType": "USER",   "content": "你好"}
     *   ]
     * }
     * </pre>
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
     * MessageType 四种角色的说明书 —— 对应教程里「角色分类(Roles)」那一节。
     *
     * <p>{@code tool}(工具角色)本项目还没接函数调用,这里只作概念说明。
     */
    @GetMapping("/roles")
    public List<PromptSupport.RoleDoc> roles() {
        return PromptSupport.roleCatalog();
    }

    /**
     * 同步对话 —— ChatModel + Prompt 的标准写法。
     *
     * <p>等价于:
     * <pre>
     *   SystemMessage systemMessage = new SystemMessage("...");
     *   UserMessage   userMessage   = new UserMessage("用户的问题");
     *   Prompt prompt = new Prompt(List.of(systemMessage, userMessage), chatOptions);
     *   chatModel.call(prompt);
     * </pre>
     */
    @GetMapping("/generate")
    public String generate(
            @RequestParam(value = "message", defaultValue = "现在是什么模型") String message,
            @RequestParam(value = "system", defaultValue = "") String system,
            @RequestParam(value = "model", defaultValue = "") String model,
            @RequestParam(value = "temperature", required = false) Double temperature,
            @RequestParam(value = "maxTokens", required = false) Integer maxTokens) {
        Resolved r = router.resolve(model);
        log.info("[v3-sync] provider={} model={} message='{}'", r.provider(), r.model(), abbr(message));
        ChatModel chatModel = router.chatModelOf(r);

        ChatResponse response = chatModel.call(buildPrompt(chatModel, r, message, system, temperature, maxTokens));
        // 正文取 getResults() 的最后一个(Anthropic 非流式下思考 Generation 排在前面)
        String answer = ChatContentSupport.extractAnswer(response);

        // 正文为空 = 思考链把 max_tokens 吃光了(stop_reason=max_tokens)。
        // 这种情况下返回空串前端只能看到空气泡,不如直接报错说清楚。
        if (answer.isBlank()) {
            String reason = ChatContentSupport.extractFinishReason(response);
            log.warn("[v3-sync] 没有正文输出,finishReason={}", reason);
            throw new ResponseStatusException(HttpStatus.INTERNAL_SERVER_ERROR,
                    ChatContentSupport.emptyAnswerTip(reason));
        }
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
        log.info("[v3-stream] provider={} model={} message='{}'", r.provider(), r.model(), abbr(message));

        ChatModel chatModel = router.chatModelOf(r);
        Prompt prompt = buildPrompt(chatModel, r, message, system, temperature, maxTokens);

        // 整条流的总时限(app.sse-timeout-ms,默认 5 分钟)
        SseEmitter emitter = new SseEmitter(sseTimeoutMs);

        SseChatSupport.pump(chatModel.stream(prompt), emitter,
                answer -> {
                    // 本路径无状态,不需要写回记忆
                },
                reason -> log.warn("[v3-stream] 没有正文输出,finishReason={} → {}",
                        reason, ChatContentSupport.emptyAnswerTip(reason)));

        return emitter;
    }

    /**
     * 组装 Prompt —— <b>本类的心脏</b>。
     *
     * <p>Prompt 里放两条消息:
     * <ol>
     *   <li>{@link SystemMessage}:系统角色 —— 身份(默认或本次请求指定)+ 输出格式规则</li>
     *   <li>{@link UserMessage}:用户角色 —— 本轮提问</li>
     * </ol>
     * 再挂上 ChatOptions(可选):本次请求想改的采样参数。
     *
     * <p><b>ChatOptions 怎么来的</b>:从 ChatModel 自己的默认选项 mutate 一份再改 ——
     * <b>不能</b> new 一个空的 ChatOptions 塞进去:
     * {@code AnthropicChatModel} 只会认 {@code AnthropicChatOptions},
     * 塞个通用 ChatOptions 进去,model / max_tokens / 思考预算全丢,请求直接废掉。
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
     * <p>⚠️ max_tokens 是「思考 + 正文」的<b>总预算</b>。Anthropic 开了 extended thinking 时,
     * 如果本次请求把 max_tokens 改到小于等于思考预算,模型会把额度全用来思考,
     * 一个字正文都不吐(stop_reason=max_tokens)—— 这里提前拦下来,报 400 说明原因。
     */
    private ChatOptions mergeOptions(ChatModel chatModel, Resolved resolved,
                                     Double temperature, Integer maxTokens) {
        ChatOptions.Builder<?> builder = chatModel.getOptions().mutate();
        if (temperature != null) {
            builder.temperature(temperature);
        }
        if (maxTokens != null) {
            Long thinkingBudget = router.thinkingBudgetOf(resolved.provider());
            if (thinkingBudget != null && thinkingBudget > 0 && thinkingBudget >= maxTokens) {
                throw new ResponseStatusException(HttpStatus.BAD_REQUEST, String.format(
                        "maxTokens=%d 太小了:provider '%s' 开着思考链,思考预算就是 %d tokens,"
                                + "而 max_tokens 是「思考 + 正文」的总预算,必须比思考预算大,"
                                + "否则模型会把额度全用来思考、正文一个字都不吐。",
                        maxTokens, resolved.provider(), thinkingBudget));
            }
            builder.maxTokens(maxTokens);
        }
        return builder.build();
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

    /** 日志里 message 太长容易刷屏,32 字符截断 */
    private static String abbr(String s) {
        if (s == null) return "";
        return s.length() <= 32 ? s : s.substring(0, 32) + "...";
    }
}
