package com.quanxiaoha.xiaohaairobot.service;

import com.quanxiaoha.xiaohaairobot.config.ChatClientConfig;
import com.quanxiaoha.xiaohaairobot.config.ChatModelRouter;
import com.quanxiaoha.xiaohaairobot.config.ChatRetryProperties;
import com.quanxiaoha.xiaohaairobot.config.ChatModelRouter.Resolved;
import com.quanxiaoha.xiaohaairobot.config.ModelCatalogProperties;
import com.quanxiaoha.xiaohaairobot.config.SseProperties;
import com.quanxiaoha.xiaohaairobot.model.vo.chat.AiChatReqVO;
import com.quanxiaoha.xiaohaairobot.service.ChatSessionService.TurnMeta;
import com.quanxiaoha.xiaohaairobot.support.ChatPromptFactory;
import com.quanxiaoha.xiaohaairobot.support.ChatSupport;
import com.quanxiaoha.xiaohaairobot.support.LogSupport;
import com.quanxiaoha.xiaohaairobot.support.ModelErrorSupport;
import com.quanxiaoha.xiaohaairobot.support.PromptOptionsSupport;
import com.quanxiaoha.xiaohaairobot.support.SseChatSupport;
import com.quanxiaoha.xiaohaairobot.support.WebSearchSupport;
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
import java.util.concurrent.atomic.AtomicInteger;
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
 * 思考链不写进记忆;每轮结束后归档到 PostgreSQL(思考链存在 {@code t_chat_message.reasoning},
 * 供前端刷新页面后回看当时的思考过程)。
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

    /** 请求组装工厂 —— 「这一轮发给模型的请求长什么样」只有它说了算 */
    private final ChatPromptFactory promptFactory;

    /** SSE 超时配置(app.sse.timeout-ms) */
    private final SseProperties sseProps;

    /** 模型目录配置(app.models.*)—— 联网搜索的开关/参数从这儿拿 */
    private final ModelCatalogProperties catalog;

    /** 重试配置(app.chat-retry.*)—— 厂商挂起这一轮时自动重试 */
    private final ChatRetryProperties retryProps;

    /**
     * key = "provider:model" → ChatClient。
     *
     * <p>⚠️ 要缓存:每请求现建一个 ChatClient 的话,advisor 链、工具 Schema 都要重新组装一遍,
     * 白白浪费;而模型是有限几个,缓存起来正好。
     */
    private final Map<String, ChatClient> clients = new ConcurrentHashMap<>();

    public ChatCompletionService(ChatModelRouter router, ChatSupport chatSupport,
                                 ToolRegistry toolRegistry, ChatPromptFactory promptFactory,
                                 SseProperties sseProps, ModelCatalogProperties catalog,
                                 ChatRetryProperties retryProps) {
        this.router = router;
        this.chatSupport = chatSupport;
        this.toolRegistry = toolRegistry;
        this.promptFactory = promptFactory;
        this.sseProps = sseProps;
        this.catalog = catalog;
        this.retryProps = retryProps;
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
        //    ⚠️ 必须从模型默认选项 mutate 一份再改
        //    (new 一个空 ChatOptions 会把 model / api_key / max_tokens 全丢掉,见 PromptOptionsSupport)。
        ChatOptions options = PromptOptionsSupport.merge(chatModel,
                router.thinkingBudgetOf(resolved.provider()), temperature, null);
        options = WebSearchSupport.apply(options, catalog.getModels().get(resolved.provider()),
                webSearch, resolved.provider(), resolved.model());

        // ── 3. 组装本次请求:历史 + 本轮提问 + 工具 ──
        //    委托给 ChatPromptFactory:「请求长什么样」只有它说了算,
        //    这样 /chat/completion 和 /v2/ai/** 发给模型的请求是同一套。
        List<Message> history = chatSupport.history(chatId);
        List<Object> tools = toolRegistry.resolve(req.getTools());
        ChatClient.ChatClientRequestSpec spec = promptFactory.build(
                clientOf(resolved, chatModel), options, history, null, message, tools);

        // ── 4. 流式输出 ──
        // 整条流的总时限(app.sse.timeout-ms,默认 5 分钟)
        SseEmitter emitter = new SseEmitter(sseProps.getTimeoutMs());

        // 最后一次尝试的元信息(模型名从这儿取)
        AtomicReference<TurnMeta> lastAttempt = new AtomicReference<>();
        // ⚠️ 每次尝试的 token 用量单独记,这一轮结束时累加 ——
        //    重试过的请求要把几次的用量都算上,不能只记最后一次。
        AtomicInteger totalTokens = new AtomicInteger();

        // 收尾动作(写记忆 / 归档)复用 ChatSupport 的那一份实现 —— 不再各写一套
        SseChatSupport.pump(
                () -> attempt(spec, resolved, lastAttempt, totalTokens),
                retryProps.getPauseTurnAttempts(),
                emitter,
                chatSupport.turnHandler(chatId, message,
                        () -> finalMeta(lastAttempt, resolved, totalTokens.get(), webSearch), "[chat-completion] "));

        return emitter;
    }

    /**
     * 跑一次尝试 —— 订阅模型流,顺便把这一次的 token 用量记下来。
     *
     * <p>⚠️ <b>每次调用都是一条全新的流</b>:厂商把这一轮挂起时,{@code SseChatSupport}
     * 会再调一次本方法,把同一个请求原样重发一遍(见 {@code app.chat-retry.pause-turn-attempts})。
     *
     * @param spec        本次的请求描述
     * @param resolved    这次用的 (provider, 模型)
     * @param lastAttempt 收下「最后一次尝试」的元信息
     * @param totalTokens 累加每一次尝试的 token 用量
     */
    private Flux<ChatResponse> attempt(ChatClient.ChatClientRequestSpec spec, Resolved resolved,
                                       AtomicReference<TurnMeta> lastAttempt, AtomicInteger totalTokens) {
        // 这一次尝试自己的用量(中间分片的 usage 都是 0,只有最后一帧是全的)
        AtomicReference<TurnMeta> attemptMeta = new AtomicReference<>();
        return spec.stream().chatResponse()
                .doOnNext(cr -> attemptMeta.set(
                        ChatSupport.keepUsage(attemptMeta.get(), chatSupport.metaOf(cr, resolved.model()))))
                // 这一遍跑完 → 用量加进总数,模型名留给最后一次
                .doOnComplete(() -> {
                    TurnMeta m = attemptMeta.get();
                    if (m == null) {
                        return;
                    }
                    lastAttempt.set(m);
                    if (m.totalTokens() != null) {
                        totalTokens.addAndGet(m.totalTokens());
                    }
                })
                // ⚠️ 厂商的报错原文是一坨 JSON,而且全局异常处理器对不认识的异常一律回
                //    「服务器内部错误」—— 前端等于啥也没收到。这里就地翻译成一句带上下文的话。
                //    (翻译规则见 ModelErrorSupport —— 客服问答那条路径也用同一份。)
                .onErrorMap(ex -> ModelErrorSupport.wrap(ex, router, resolved));
    }

    /**
     * 这一轮最终的元信息 —— 模型名取最后一次尝试的,token 用量是<b>所有尝试加起来</b>的。
     *
     * <p>联网搜索是请求参数,模型响应里没有,所以要由发起请求的这一层告诉归档层。
     */
    private static TurnMeta finalMeta(AtomicReference<TurnMeta> lastAttempt, Resolved resolved,
                                      int totalTokens, boolean webSearch) {
        TurnMeta m = lastAttempt.get();
        String model = (m == null || m.model() == null || m.model().isBlank())
                ? resolved.model() : m.model();
        return new TurnMeta(model, totalTokens, webSearch);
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
}
