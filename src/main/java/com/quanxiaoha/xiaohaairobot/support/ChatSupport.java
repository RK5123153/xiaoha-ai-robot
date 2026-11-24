package com.quanxiaoha.xiaohaairobot.support;

import com.quanxiaoha.xiaohaairobot.config.ChatClientConfig;
import com.quanxiaoha.xiaohaairobot.config.ModelCatalogProperties;
import com.quanxiaoha.xiaohaairobot.config.SseProperties;
import com.quanxiaoha.xiaohaairobot.config.ToolProperties;
import com.quanxiaoha.xiaohaairobot.service.ChatSessionService;
import com.quanxiaoha.xiaohaairobot.service.ChatSessionService.TurnMeta;
import com.quanxiaoha.xiaohaairobot.tools.ToolCallBudget;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.ai.chat.client.ChatClient;
import org.springframework.ai.chat.memory.ChatMemory;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.messages.Message;
import org.springframework.ai.chat.messages.UserMessage;
import org.springframework.ai.chat.metadata.ChatResponseMetadata;
import org.springframework.ai.chat.metadata.Usage;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.stereotype.Component;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;
import reactor.core.publisher.Flux;

import java.util.List;
import java.util.concurrent.atomic.AtomicReference;

/**
 * 聊天管线 —— 组装请求、跑模型、回写记忆,SSE 输出。
 *
 * <p>抽出来是为了让 {@code /mcp/ai/**} 复用同一套逻辑;记忆只回写正文,思考链不落盘。
 *
 * <p>一轮对话结束后会写两处:<b>上下文记忆</b>(Cassandra,滑动窗口)给模型当上下文,
 * <b>完整归档</b>(PostgreSQL 的 t_chat / t_chat_message)留着以后查历史。
 */
@Component
public class ChatSupport {

    private static final Logger log = LoggerFactory.getLogger(ChatSupport.class);

    private final ChatClient chatClient;

    /** 聊天记忆 —— 显式管理(只回写正文),不用 MessageChatMemoryAdvisor */
    private final ChatMemory chatMemory;

    /** SSE 超时配置(app.sse.timeout-ms) */
    private final SseProperties sseProps;

    /** 工具相关配置(单次请求最多调几次工具) */
    private final ToolProperties toolProps;

    /** 会话归档(写 PostgreSQL) */
    private final ChatSessionService sessions;

    /** 默认模型名 —— 归档时 provider 没回传模型名就拿它兜底 */
    private final String defaultModelName;

    public ChatSupport(ChatClient chatClient, ChatMemory chatMemory, SseProperties sseProps,
                       ToolProperties toolProps, ChatSessionService sessions,
                       ModelCatalogProperties catalog) {
        this.chatClient = chatClient;
        this.chatMemory = chatMemory;
        this.sseProps = sseProps;
        this.toolProps = toolProps;
        this.sessions = sessions;
        this.defaultModelName = (catalog == null) ? null : catalog.resolveDefaultModel();
    }

    /** 读历史对话;chatId 不存在时返回空列表 */
    public List<Message> history(String chatId) {
        List<Message> history = chatMemory.get(chatId);
        return (history == null) ? List.of() : history;
    }

    /**
     * 写回记忆:只写「本轮提问 + 本轮正文」,思考链永不落盘。
     *
     * <p>同时把这一轮归档到 PostgreSQL(完整留档)。
     *
     * <p>⚠️ <b>记忆(Cassandra)和归档(PostgreSQL)是两回事,别让前者连累后者</b>:
     * Cassandra 抖一下(节点重启 / 网络闪断)就把整轮对话从「完整留档」里抹掉,太亏了 ——
     * 归档是给人看的全量历史,记忆只是给模型当上下文的近场窗口,没了顶多丢上下文。
     *
     * <p>而且这个方法跑在 SSE 的回调里:异常往上抛会被 reactor 当成「流失败」——
     * 前端明明已经收到完整回答了,却又收到一个 error 事件,凭空多一个「出错了」。
     */
    public void remember(String chatId, String userMessage, String assistantAnswer, TurnMeta meta) {
        try {
            chatMemory.add(chatId, List.of(
                    new UserMessage(userMessage),
                    new AssistantMessage(assistantAnswer)));
        } catch (RuntimeException e) {
            // 记一条 WARN 就往下走:归档照写,这一轮在历史里不会丢
            log.warn("[chat-memory] 写回记忆失败,chatId={}: {}", chatId, e.getMessage());
        }
        archive(chatId, userMessage, assistantAnswer, meta, ChatSessionService.STATUS_COMPLETED);
    }

    /**
     * 组装本次请求的 spec —— 消息的<b>角色</b>在这一步定下来。
     *
     * <p>ChatClient 拼 Prompt 的顺序固定:[system 消息] + [messages(...) 里的历史] + [user 本轮提问]。
     *
     * @param history 历史对话(记忆里存的只有干净的正文)
     * @param system  本次请求的系统角色(空 → 用全局默认身份)
     * @param message 本轮用户提问
     * @param tools   要启用的工具(空 = 不启用,模型就是普通聊天)
     */
    public ChatClient.ChatClientRequestSpec spec(List<Message> history, String system, String message,
                                                 List<Object> tools) {
        ChatClient.ChatClientRequestSpec spec = chatClient.prompt()
                .messages(history)
                .system(ChatClientConfig.composeSystem(system))
                .user(message)
                // 工具调用预算:每次请求一个新的计数(见 ToolCallBudget 的说明)
                .toolContext(ToolCallBudget.newContext(toolProps.getMaxCallsPerRequest(),
                        toolProps.getMaxToolCallMillis()));

        // ⚠️ tools 一个都不开时不要调 .tools(...):不传就是「模型看不到任何工具」。
        if (tools != null && !tools.isEmpty()) {
            spec.tools(tools.toArray());
        }
        return spec;
    }

    /**
     * 同步对话:一次性返回正文。
     *
     * <p>本轮结束后自动写回记忆(Cassandra)并归档(PostgreSQL),调用方不用再自己调 {@code remember}。
     *
     * @param chatId 会话 ID(前端传的 chatId;归档时当 t_chat.uuid 用)
     * @return 正文(模型没吐出正文时抛 500,把原因说清楚)
     */
    public String call(String chatId, List<Message> history, String system, String message,
                       List<Object> tools) {
        ChatResponse cr = spec(history, system, message, tools).call().chatResponse();
        TurnMeta meta = metaOf(cr);
        String answer;
        try {
            answer = ChatContentSupport.requireAnswer(cr);
        } catch (RuntimeException e) {
            // 模型没吐出正文(多半是思考链吃光了 max_tokens)—— 这一轮记成「中断」,别当成成功归档
            archive(chatId, message, "", meta, ChatSessionService.STATUS_INTERRUPTED);
            throw e;
        }
        remember(chatId, message, answer, meta);
        return answer;
    }

    /**
     * 流式对话:SSE 输出,浏览器 EventSource / 前端 fetch+ReadableStream 都能消费。
     *
     * <p>事件分流由 {@link SseChatSupport} 统一处理,回调只拿到「正文」,思考链不会流进记忆。
     *
     * ⚠️ 走 spec 而不是 ChatModel,是为了从 .content() 改成 .chatResponse() 拿到 metadata 做 thinking 分流。
     *
     * @param chatId 会话 ID(流结束后把正文写回它的记忆)
     */
    public SseEmitter stream(List<Message> history, String system, String message, List<Object> tools, String chatId) {
        // 整条流的总时限(app.sse-timeout-ms,默认 5 分钟)
        SseEmitter emitter = new SseEmitter(sseProps.getTimeoutMs());

        // ⚠️ token 计数只在最后一个 chunk 才填全,中间 chunk 的 usage 全是 0 ——
        //    这里只保留「最后一个带 usage 的 chunk」的元信息,流结束时一次性用掉。
        AtomicReference<TurnMeta> metaRef = new AtomicReference<>();
        Flux<ChatResponse> flux = spec(history, system, message, tools).stream().chatResponse()
                .doOnNext(cr -> {
                    TurnMeta m = metaOf(cr);
                    if (m != null) {
                        metaRef.set(m);
                    }
                });

        SseChatSupport.pump(
                flux,
                emitter,
                // 流正常结束 → 只把正文写回记忆 + 归档
                answer -> remember(chatId, message, answer, metaRef.get()),
                // 一条正文都没有 → 记日志(前端已经收到 error 事件了),这一轮按「中断」归档
                reason -> {
                    log.warn("[stream] 没有正文输出,chatId={} finishReason={} → {}",
                            chatId, reason, ChatContentSupport.emptyAnswerTip(reason));
                    archive(chatId, message, "", metaRef.get(), ChatSessionService.STATUS_INTERRUPTED);
                },
                // 流报错(上游挂了 / 连接断了)→ 这一轮按「出错」归档
                error -> {
                    log.warn("[stream] 调用出错,chatId={}: {}", chatId, error.getMessage());
                    archive(chatId, message, "", metaRef.get(), ChatSessionService.STATUS_ERROR);
                });

        return emitter;
    }

    /**
     * 归档一轮「没成」的话 —— 模型没吐出正文(interrupted)/ 调用出错(error)。
     *
     * <p>失败也要留痕:不然会话列表里会凭空少一轮,用户看着像「没发过这条」。
     *
     * @param chatId      会话 ID
     * @param userMessage 本轮的用户提问
     * @param meta        模型名 / token / 有没有联网搜索
     * @param status      见 {@code ChatSessionService.STATUS_*}
     */
    public void archiveFailure(String chatId, String userMessage, TurnMeta meta, String status) {
        archive(chatId, userMessage, "", meta, status);
    }

    /**
     * 归档到 PostgreSQL —— <b>失败只记日志</b>。
     *
     * <p>数据库挂了只该丢归档,不该让用户的对话报 500 —— 所以这里吞掉异常。
     */
    private void archive(String chatId, String userMessage, String assistantAnswer,
                         TurnMeta meta, String status) {
        try {
            sessions.record(chatId, userMessage, assistantAnswer,
                    (meta == null) ? TurnMeta.empty() : meta, status);
        } catch (RuntimeException e) {
            log.warn("[chat-session] 归档失败 chatId={} status={}: {}", chatId, status, e.getMessage());
        }
    }

    /**
     * 从模型响应里取「模型名 + token 用量」—— 给归档记录填 t_chat_message.model / token_count。
     *
     * <p>⚠️ provider 不一定回传模型名(Anthropic 协议就不回),拿不到就用配置的默认模型名兜底;
     * token 用量有些 provider 也不回(拿不到就记 0)。
     */
    private TurnMeta metaOf(ChatResponse cr) {
        return metaOf(cr, defaultModelName);
    }

    /**
     * 从模型响应里取「模型名 + token 用量」—— 兜底模型名由调用方给。
     *
     * <p>动态选模型的路径({@code /chat/completion})知道本次用的是哪个模型,
     * 兜底就该用它,而不是全局的默认模型名。
     *
     * @param cr             模型响应
     * @param fallbackModel  provider 没回传模型名时的兜底值
     */
    public TurnMeta metaOf(ChatResponse cr, String fallbackModel) {
        String model = null;
        Integer tokens = null;
        if (cr != null && cr.getMetadata() != null) {
            ChatResponseMetadata metadata = cr.getMetadata();
            model = metadata.getModel();
            Usage usage = metadata.getUsage();
            if (usage != null) {
                Integer total = usage.getTotalTokens();
                if (total != null && total > 0) {
                    tokens = total;
                }
            }
        }
        if (model == null || model.isBlank()) {
            model = fallbackModel;
        }
        return new TurnMeta(model, tokens, false);
    }
}
