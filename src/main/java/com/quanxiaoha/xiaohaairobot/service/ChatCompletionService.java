package com.quanxiaoha.xiaohaairobot.service;

import com.quanxiaoha.xiaohaairobot.config.ChatClientConfig;
import com.quanxiaoha.xiaohaairobot.config.ChatModelRouter;
import com.quanxiaoha.xiaohaairobot.config.ChatModelRouter.Resolved;
import com.quanxiaoha.xiaohaairobot.config.ModelCatalogProperties;
import com.quanxiaoha.xiaohaairobot.config.SseProperties;
import com.quanxiaoha.xiaohaairobot.config.ToolProperties;
import com.quanxiaoha.xiaohaairobot.exception.ModelCallException;
import com.quanxiaoha.xiaohaairobot.model.vo.chat.AiChatReqVO;
import com.quanxiaoha.xiaohaairobot.service.ChatSessionService.TurnMeta;
import com.quanxiaoha.xiaohaairobot.support.ChatContentSupport;
import com.quanxiaoha.xiaohaairobot.support.ChatSupport;
import com.quanxiaoha.xiaohaairobot.support.LogSupport;
import com.quanxiaoha.xiaohaairobot.support.PromptOptionsSupport;
import com.quanxiaoha.xiaohaairobot.support.SseChatSupport;
import com.quanxiaoha.xiaohaairobot.support.WebSearchSupport;
import com.quanxiaoha.xiaohaairobot.tools.ToolCallBudget;
import com.quanxiaoha.xiaohaairobot.tools.ToolRegistry;
import lombok.extern.slf4j.Slf4j;
import org.springframework.ai.chat.client.ChatClient;
import org.springframework.ai.chat.messages.Message;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.prompt.ChatOptions;
import org.springframework.stereotype.Service;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;
import reactor.core.publisher.Flux;

import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicReference;

/**
 * 流式对话 —— 把「动态选模型 + 会话记忆 + 联网搜索 + 工具调用」整合到一次请求里。
 *
 * <p>对应 {@code POST /chat/completion}(入参 {@code AiChatReqVO},出参 SSE)。
 *
 * <p><b>为什么不用 {@code /v2/ai/**} 那套</b>:那边用的是注入进来的那个 ChatClient,
 * 它绑死在「默认 provider 的默认模型」上,没法按请求换模型。本类自己按 (provider, model)
 * 取 ChatModel 并缓存对应的 ChatClient,才能做到「同一个接口,这次用 M3、下次用 deepseek」。
 *
 * <p><b>记忆</b>:和 {@code /v2/ai/**} 一样 —— 读 Cassandra 的滑动窗口,只回写「用户提问 + 助手正文」,
 * 思考链永不落盘;每轮结束后归档到 PostgreSQL。
 */
@Service
@Slf4j
public class ChatCompletionService {

    /** 前端没传 chatId 时用的会话 ID(所有这类请求共用一个上下文) */
    public static final String DEFAULT_CHAT_ID = "default";

    /** 模型路由:把「模型名」解析成 (provider, 模型 ID),再取到对应的 ChatModel */
    private final ChatModelRouter router;

    /** 聊天管线(读历史 / 回写记忆 / 归档)—— 复用它,别在这儿另写一份 */
    private final ChatSupport chatSupport;

    /** 工具注册表 —— 把「工具名」解析成真正要交给模型的工具 */
    private final ToolRegistry toolRegistry;

    /** 工具相关配置(单次请求最多调几次工具) */
    private final ToolProperties toolProps;

    /** SSE 超时配置(app.sse.timeout-ms) */
    private final SseProperties sseProps;

    /** 模型目录配置(app.models.*)—— 联网搜索的开关/参数从这儿拿 */
    private final ModelCatalogProperties catalog;

    /**
     * key = "provider:model" → ChatClient。
     *
     * <p>⚠️ 要缓存:每请求现建一个 ChatClient 的话,advisor 链、工具 Schema 都要重新组装一遍,
     * 白白浪费;而模型是有限几个,缓存起来正好。
     */
    private final Map<String, ChatClient> clients = new ConcurrentHashMap<>();

    public ChatCompletionService(ChatModelRouter router, ChatSupport chatSupport,
                                 ToolRegistry toolRegistry, ToolProperties toolProps,
                                 SseProperties sseProps, ModelCatalogProperties catalog) {
        this.router = router;
        this.chatSupport = chatSupport;
        this.toolRegistry = toolRegistry;
        this.toolProps = toolProps;
        this.sseProps = sseProps;
        this.catalog = catalog;
    }

    /**
     * 一轮流式对话 —— SSE 输出。
     *
     * @param req 入参(消息 / 会话 ID / 模型名 / 联网搜索 / 温度 / 工具)
     * @return 已经开跑的 emitter
     */
    public SseEmitter complete(AiChatReqVO req) {
        String message = req.getMessage();
        String chatId = (req.getChatId() == null || req.getChatId().isBlank())
                ? DEFAULT_CHAT_ID : req.getChatId().trim();
        boolean webSearch = req.networkSearchEnabled();
        double temperature = req.temperatureOrDefault();

        // ── 1. 动态路由到模型(教程里的「动态设置调用的模型名称」)──
        //    modelName 认 provider 名 / 别名 / 模型清单里的 code / 完整模型 ID;不传走默认模型。
        Resolved resolved = router.resolve(req.getModelName());
        ChatModel chatModel = router.chatModelOf(resolved);
        log.info("[chat-completion] chatId={} provider={} model={} webSearch={} temperature={} message='{}'",
                chatId, resolved.provider(), resolved.model(), webSearch, temperature, LogSupport.abbr(message));

        // ── 2. 本次请求生效中的采样参数 + 联网搜索开关 ──
        //    ⚠️ 必须从模型默认选项 mutate 一份再改(见 PromptOptionsSupport 的说明):
        //    new 一个空 ChatOptions 会把 model / api_key / max_tokens 全丢掉,请求直接废掉。
        ChatOptions options = PromptOptionsSupport.merge(chatModel,
                router.thinkingBudgetOf(resolved.provider()), temperature, null);
        options = WebSearchSupport.apply(options, catalog.getModels().get(resolved.provider()),
                webSearch, resolved.provider(), resolved.model());

        // ── 3. 组装本次请求:历史 + 本轮提问 + 工具 ──
        List<Message> history = chatSupport.history(chatId);
        ChatClient.ChatClientRequestSpec spec = clientOf(resolved, chatModel).prompt()
                // ChatClient 要的是「构造器」而不是「构造好的选项」—— 从上面那份再 mutate 一份
                .options(options.mutate())
                .messages(history)
                .system(ChatClientConfig.DEFAULT_SYSTEM)
                .user(message)
                // 工具调用预算:每次请求一个新的计数(见 ToolCallBudget 的说明)
                .toolContext(ToolCallBudget.newContext(toolProps.getMaxCallsPerRequest(),
                        toolProps.getMaxToolCallMillis()));

        // ⚠️ tools 一个都不开时不要调 .tools(...):不传就是「模型看不到任何工具」。
        List<Object> tools = toolRegistry.resolve(req.getTools());
        if (!tools.isEmpty()) {
            spec.tools(tools.toArray());
        }

        // ── 4. 流式输出 ──
        // 整条流的总时限(app.sse.timeout-ms,默认 5 分钟)
        SseEmitter emitter = new SseEmitter(sseProps.getTimeoutMs());

        // ⚠️ token 计数只在最后一个 chunk 才填全,中间 chunk 的 usage 全是 0 ——
        //    这里只保留「最后一个带 usage 的 chunk」的元信息,流结束时一次性用掉。
        AtomicReference<TurnMeta> metaRef = new AtomicReference<>();
        Flux<ChatResponse> flux = spec.stream().chatResponse()
                .doOnNext(cr -> metaRef.set(chatSupport.metaOf(cr, resolved.model())))
                // ⚠️ 厂商的报错原文是一坨 JSON,而且全局异常处理器对不认识的异常一律回
                //    「服务器内部错误」—— 前端等于啥也没收到。这里就地翻译成一句带上下文的话。
                .onErrorMap(ex -> new ModelCallException(errorTip(ex, resolved), ex));

        SseChatSupport.pump(
                flux,
                emitter,
                // 流正常结束 → 只把正文写回记忆 + 归档(并记下这一轮有没有联网搜索)
                answer -> chatSupport.remember(chatId, message, answer,
                        withWebSearch(metaRef.get(), webSearch)),
                // 一条正文都没有 → 记日志(前端已经收到 error 事件了),这一轮按「中断」归档
                reason -> {
                    log.warn("[chat-completion] 没有正文输出,chatId={} finishReason={} → {}",
                            chatId, reason, ChatContentSupport.emptyAnswerTip(reason));
                    chatSupport.archiveFailure(chatId, message, withWebSearch(metaRef.get(), webSearch),
                            ChatSessionService.STATUS_INTERRUPTED);
                },
                // 流报错(上游挂了 / 连接断了)→ 这一轮按「出错」归档
                error -> {
                    log.warn("[chat-completion] 调用出错,chatId={}: {}", chatId, error.getMessage());
                    chatSupport.archiveFailure(chatId, message, withWebSearch(metaRef.get(), webSearch),
                            ChatSessionService.STATUS_ERROR);
                });

        return emitter;
    }

    /**
     * 取(并缓存)这个模型对应的 ChatClient。
     *
     * <p>advisor 链和系统提示词跟默认那个 ChatClient 完全一致(共用 {@code ChatClientConfig} 里的同一份),
     * 免得「同一个问题,走这个接口和走 /v2/ai 的日志格式不一样」。
     */
    private ChatClient clientOf(Resolved resolved, ChatModel chatModel) {
        return clients.computeIfAbsent(resolved.provider() + ":" + resolved.model(),
                key -> ChatClient.builder(chatModel)
                        .defaultSystem(ChatClientConfig.DEFAULT_SYSTEM)
                        .defaultAdvisors(ChatClientConfig.defaultAdvisors())
                        .build());
    }

    /**
     * 给元信息补上「这一轮有没有联网搜索」—— 联网搜索是请求参数,模型响应里没有。
     *
     * <p>meta 为 null(流一个 chunk 都没有)时兜个空值,别 NPE。
     */
    private static TurnMeta withWebSearch(TurnMeta meta, boolean webSearch) {
        return (meta == null) ? TurnMeta.empty().withWebSearch(webSearch) : meta.withWebSearch(webSearch);
    }

    /**
     * 厂商报错 → 一句能照着改的话。
     *
     * <p>厂商原文是 JSON,里面只有 {@code message} 有用;再附上「这个 provider 下到底有哪些模型能用」——
     * 用户看到「unknown model 'xxx'」时最需要的就是这个:下一步该传什么。
     *
     * @param ex       厂商的原始异常
     * @param resolved 本次路由到的 (provider, 模型 ID)
     */
    private String errorTip(Throwable ex, Resolved resolved) {
        String tip = ChatContentSupport.errorTip(ex);
        List<String> available = router.availableModels(resolved.provider());
        if (!available.isEmpty()) {
            tip = tip + "。可用模型:" + String.join("、", available);
        }
        return tip;
    }
}
