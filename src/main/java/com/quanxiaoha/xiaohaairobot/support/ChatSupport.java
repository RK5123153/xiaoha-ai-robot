package com.quanxiaoha.xiaohaairobot.support;

import com.quanxiaoha.xiaohaairobot.config.ChatRetryProperties;
import com.quanxiaoha.xiaohaairobot.config.ModelCatalogProperties;
import com.quanxiaoha.xiaohaairobot.config.SseProperties;
import com.quanxiaoha.xiaohaairobot.service.ChatSessionService;
import com.quanxiaoha.xiaohaairobot.service.ChatSessionService.TurnMeta;
import com.quanxiaoha.xiaohaairobot.service.ChatTurnRecorder;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.ai.chat.client.ChatClient;
import org.springframework.ai.chat.memory.ChatMemory;
import org.springframework.ai.chat.messages.Message;
import org.springframework.ai.chat.metadata.ChatResponseMetadata;
import org.springframework.ai.chat.metadata.Usage;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.stereotype.Component;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;
import reactor.core.publisher.Flux;

import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Supplier;

/**
 * 聊天管线 —— 组装请求、跑模型、回写记忆,SSE 输出。
 *
 * <p>抽出来是为了让 {@code /mcp/ai/**} 复用同一套逻辑。
 *
 * <p>一轮对话结束后会写两处:<b>上下文记忆</b>(Cassandra,滑动窗口)给模型当上下文,
 * <b>完整归档</b>(PostgreSQL 的 t_chat / t_chat_message)留着以后查历史 ——
 * 这两处由 {@link ChatTurnRecorder} 按端口( {@link TurnStore} )分发,本类不关心具体写到哪。
 *
 * <p>本类只负责「跑一轮对话」,不负责「请求长什么样」(那是 {@link ChatPromptFactory} 的事)
 * 也不负责「三种结局怎么落库」(那是 {@link #turnHandler} 的事)——
 * 三件事各归一处,新增一条对话路径时不用再抄一遍。
 */
@Component
public class ChatSupport {

    private static final Logger log = LoggerFactory.getLogger(ChatSupport.class);

    private final ChatClient chatClient;

    /** 聊天记忆 —— 显式管理(只回写正文),不用 MessageChatMemoryAdvisor */
    private final ChatMemory chatMemory;

    /** SSE 超时配置(app.sse.timeout-ms) */
    private final SseProperties sseProps;

    /** 请求组装工厂 */
    private final ChatPromptFactory promptFactory;

    /** 一轮对话的落库编排(记忆 / 归档) */
    private final ChatTurnRecorder turnRecorder;

    /** 重试配置(app.chat-retry.*)—— 厂商挂起这一轮时自动重试 */
    private final ChatRetryProperties retryProps;

    /** 默认模型名 —— 归档时 provider 没回传模型名就拿它兜底 */
    private final String defaultModelName;

    public ChatSupport(ChatClient chatClient, ChatMemory chatMemory, SseProperties sseProps,
                       ChatPromptFactory promptFactory, ChatTurnRecorder turnRecorder,
                       ModelCatalogProperties catalog, ChatRetryProperties retryProps) {
        this.chatClient = chatClient;
        this.chatMemory = chatMemory;
        this.sseProps = sseProps;
        this.promptFactory = promptFactory;
        this.turnRecorder = turnRecorder;
        this.retryProps = retryProps;
        this.defaultModelName = (catalog == null) ? null : catalog.resolveDefaultModel();
    }

    /**
     * 读历史对话;chatId 不存在时返回空列表。
     *
     * <p>⚠️ 按 chatId 取:这是「每个对话各自独立记忆」的落点 —— 不同 chatId 读的是 Cassandra 里
     * 不同的会话分区,互不串味(内置的 {@code MessageChatMemoryAdvisor} 做不到这点:它的
     * conversationId 是写死的,所以本项目不用它,记忆显式管理)。
     *
     * <p>注入条数打一条 INFO:从日志就能确认「这一轮带上了多少历史」——
     * 记忆没生效、被窗口裁掉、或者串了别的会话,一眼就能看出来。
     */
    public List<Message> history(String chatId) {
        List<Message> history = chatMemory.get(chatId);
        if (history == null) {
            history = List.of();
        }
        // 记忆里是 [u1, a1, u2, a2, …] 一轮两条,所以条数 ÷ 2 ≈ 轮数
        log.info("[memory] chatId={} 注入历史 {} 条(约 {} 轮)", chatId, history.size(), history.size() / 2);
        return history;
    }

    /**
     * 合并两片元信息 —— <b>token 数取「有值的那一个」,不抹掉已经记下的</b>。
     *
     * <p>⚠️ 为什么不能无脑覆盖:Anthropic 流式协议里 usage 只在<b>最后一帧</b>给全,
     * 中间帧的 usage 是 0/null。工具调用还会跑多轮模型 —— 后一轮的头几帧没有 usage,
     * 无脑覆盖就把前面记下的 token 数抹成 null,归档里的 {@code total_tokens} 永远是 0。
     *
     * @param current   已经记下的(可为 null)
     * @param candidate 新的一帧(可为 null)
     * @return 该保留的那一份
     */
    public static TurnMeta keepUsage(TurnMeta current, TurnMeta candidate) {
        if (candidate == null) {
            return current;
        }
        if (current == null) {
            return candidate;
        }
        // 新的一帧没带 usage → 保住已有的(它记着真正的 token 数)
        if (candidate.totalTokens() == null || candidate.totalTokens() <= 0) {
            return current;
        }
        return candidate;
    }

    /**
     * 写回记忆 + 归档:这一轮成功了。
     *
     * <p>具体写到哪儿由 {@link ChatTurnRecorder} 按端口分发(记忆 / 归档),
     * 本类不关心「谁收不收这一轮」的规则。
     *
     * @param chatId          会话 ID(记忆和归档都按它分桶)
     * @param userMessage     本轮用户提问(原文)
     * @param assistantAnswer 助手本轮回复(纯正文)
     * @param meta            模型名 / token 用量
     */
    public void remember(String chatId, String userMessage, String assistantAnswer, TurnMeta meta) {
        remember(chatId, userMessage, assistantAnswer, meta, null);
    }

    /**
     * 写回记忆 + 归档:这一轮成功了,<b>并且带上了思考链</b>。
     *
     * <p>⚠️ 思考链只进归档({@code t_chat_message.reasoning}),不进记忆 ——
     * 记忆那侧只写正文,思考链进了上下文模型后面几轮就会跟着英文推理流说话。
     *
     * @param chatId          会话 ID(记忆和归档都按它分桶)
     * @param userMessage     本轮用户提问(原文)
     * @param assistantAnswer 助手本轮回复(纯正文)
     * @param meta            模型名 / token 用量
     * @param reasoning       思考链全文(没有推理模型时是 null)
     */
    public void remember(String chatId, String userMessage, String assistantAnswer, TurnMeta meta,
                         String reasoning) {
        this.turnRecorder.record(new TurnRecord(chatId, userMessage, assistantAnswer, meta,
                ChatSessionService.STATUS_COMPLETED, reasoning));
    }

    /**
     * 组装本次请求的 spec —— 消息的<b>角色</b>在这一步定下来。
     *
     * <p>委托给 {@link ChatPromptFactory}:「请求长什么样」只有它说了算,
     * 这样 {@code /chat/completion} 和 {@code /v2/ai/**} 发给模型的请求才是同一套。
     *
     * @param history 历史对话(记忆里存的只有干净的正文)
     * @param system  本次请求的系统角色(空 → 用全局默认身份)
     * @param message 本轮用户提问(拼成 user 消息)
     * @param tools   要启用的工具(空 = 不启用,模型就是普通聊天)
     */
    public ChatClient.ChatClientRequestSpec spec(List<Message> history, String system, String message,
                                                 List<Object> tools) {
        return this.promptFactory.build(this.chatClient, null, history, system, message, tools);
    }

    /**
     * 同步对话:一次性返回正文。
     *
     * <p>本轮结束后自动写回记忆(Cassandra)并归档(PostgreSQL),调用方不用再自己调 {@code remember}。
     *
     * <p>⚠️ <b>厂商把这一轮挂起时自动重试</b>:{@code finishReason=pause_turn} 时
     * 原样重发同一个请求(见 {@code app.chat-retry.pause-turn-attempts})——
     * 流式路径是这么处理的,同步路径也得跟上,不然同一个问题走两个接口表现不一样。
     *
     * @param chatId  会话 ID(前端传的 chatId;归档时当 t_chat.uuid 用)
     * @param history 历史对话(记忆里存的只有干净的正文)
     * @param system  本次请求的系统角色(空 → 用全局默认身份)
     * @param message 本轮用户提问(拼成 user 消息)
     * @param tools   要启用的工具(空 = 不启用,模型就是普通聊天)
     * @return 正文(模型没吐出正文时抛 500,把原因说清楚)
     */
    public String call(String chatId, List<Message> history, String system, String message,
                       List<Object> tools) {
        int maxAttempts = Math.max(1, retryProps.getPauseTurnAttempts());
        for (int attempt = 1; ; attempt++) {
            ChatResponse cr = spec(history, system, message, tools).call().chatResponse();
            TurnMeta meta = metaOf(cr);
            String answer = ChatContentSupport.extractAnswer(cr);
            if (!answer.isBlank()) {
                // ⚠️ 非流式下 reasoning_content 直接挂在最后一个 Generation 的 message 上,
                //    不用做累积值换算(流式那边要换算,见 StreamChunkExtractor)。
                remember(chatId, message, answer, meta, ChatContentSupport.extractReasoning(cr));
                return answer;
            }
            String reason = ChatContentSupport.extractFinishReason(cr);
            if (attempt < maxAttempts && ChatContentSupport.shouldRetry(reason, true)) {
                log.warn("[call] 这一轮没有正文(finishReason={}),第 {} 次尝试"
                        + " → 自动重试(第 {} 次尝试)", reason, attempt, attempt + 1);
                continue;
            }
            // 真的没答出来(多半是思考链吃光了 max_tokens)—— 这一轮记成「中断」,别当成成功归档
            archiveFailure(chatId, message, meta, ChatSessionService.STATUS_INTERRUPTED);
            throw ChatContentSupport.emptyAnswerException(reason, attempt);
        }
    }

    /**
     * 流式对话:SSE 输出,浏览器 EventSource / 前端 fetch+ReadableStream 都能消费。
     *
     * <p>事件分流由 {@link SseChatSupport} 统一处理,回调只拿到「正文」,思考链不会流进记忆。
     *
     * ⚠️ 走 spec 而不是 ChatModel,是为了从 .content() 改成 .chatResponse() 拿到 metadata 做 thinking 分流。
     *
     * @param history 历史对话(记忆里存的只有干净的正文)
     * @param system  本次请求的系统角色(空 → 用全局默认身份)
     * @param message 本轮用户提问(拼成 user 消息)
     * @param tools   要启用的工具(空 = 不启用,模型就是普通聊天)
     * @param chatId  会话 ID(流结束后把正文写回它的记忆)
     */
    public SseEmitter stream(List<Message> history, String system, String message, List<Object> tools, String chatId) {
        // 整条流的总时限(app.sse.timeout-ms,默认 5 分钟)
        SseEmitter emitter = new SseEmitter(sseProps.getTimeoutMs());

        // 最后一次尝试的元信息(模型名从这儿取)
        AtomicReference<TurnMeta> lastAttempt = new AtomicReference<>();

        // ⚠️ 每次尝试的 token 用量单独记,这一轮结束时累加 ——
        //    重试过的请求要把几次的用量都算上,不能只记最后一次。
        AtomicInteger totalTokens = new AtomicInteger();

        SseChatSupport.pump(
                () -> attempt(history, system, message, tools, lastAttempt, totalTokens),
                retryProps.getPauseTurnAttempts(),
                emitter,
                turnHandler(chatId, message,
                        () -> finalMeta(lastAttempt, totalTokens.get()), "[stream]"));

        return emitter;
    }

    /**
     * 跑一次尝试 —— 订阅模型流,顺便把这一次的 token 用量记下来。
     *
     * <p>⚠️ <b>每次调用都是一条全新的流</b>:厂商把这一轮挂起时,{@code SseChatSupport}
     * 会再调一次本方法,把同一个请求原样重发一遍。
     */
    private Flux<ChatResponse> attempt(List<Message> history, String system, String message,
                                       List<Object> tools, AtomicReference<TurnMeta> lastAttempt,
                                       AtomicInteger totalTokens) {
        // 这一次尝试自己的用量(中间分片的 usage 都是 0,只有最后一帧是全的)
        AtomicReference<TurnMeta> attemptMeta = new AtomicReference<>();
        return spec(history, system, message, tools).stream().chatResponse()
                .doOnNext(cr -> attemptMeta.set(keepUsage(attemptMeta.get(), metaOf(cr))))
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
                });
    }

    /**
     * 这一轮最终的元信息 —— 模型名取最后一次尝试的,token 用量是<b>所有尝试加起来</b>的。
     */
    private TurnMeta finalMeta(AtomicReference<TurnMeta> lastAttempt, int totalTokens) {
        TurnMeta m = lastAttempt.get();
        if (m == null) {
            return new TurnMeta(defaultModelName, totalTokens, false);
        }
        return new TurnMeta(m.model(), totalTokens, m.webSearch());
    }

    /**
     * 一轮对话的收尾动作(完成 / 没正文 / 出错)—— 各条对话路径共用同一份实现。
     *
     * <p>⚠️ 元信息用 {@link Supplier} 而不是直接传值:token 数和模型名只有流跑完才知道,
     * 所以这里传的是「到时候去拿」的引用,不是当下的快照。
     *
     * @param chatId      会话 ID
     * @param userMessage 本轮的用户提问
     * @param meta        这一轮的元信息(流结束时才有值)
     * @param logTag      日志前缀(区分是哪条路径的)
     * @return 交给 {@link SseChatSupport#pump} 的收尾动作
     */
    public TurnHandler turnHandler(String chatId, String userMessage,
                                   Supplier<TurnMeta> meta, String logTag) {
        return new TurnHandler() {

            @Override
            public void onAnswer(String answer, String reasoning) {
                // 流正常结束 → 正文写回记忆 + 归档(思考链只进归档,记忆侧不收)
                remember(chatId, userMessage, answer, meta.get(), reasoning);
            }

            @Override
            public void onEmpty(String reason, int attempts) {
                // 一条正文都没有 → 记日志(前端已经收到 error 事件了),这一轮按「中断」归档
                // ⚠️ 文案要跟前端收到的那条一致(同一份 emptyAnswerTip + 同样的尝试次数),
                //    不然用户刷新页面看到的和当时屏幕上看到的不一样。
                String tip = ChatContentSupport.emptyAnswerTip(reason, attempts);
                log.warn("{}没有正文输出,chatId={} finishReason={} 试了 {} 次 → {}",
                        logTag, chatId, reason, attempts, tip);
                archiveFailure(chatId, userMessage, meta.get(), ChatSessionService.STATUS_INTERRUPTED, tip);
            }

            @Override
            public void onError(Throwable error) {
                // 流报错(上游挂了 / 连接断了)→ 这一轮按「出错」归档
                log.warn("{}调用出错,chatId={}: {}", logTag, chatId, error.getMessage());
                archiveFailure(chatId, userMessage, meta.get(), ChatSessionService.STATUS_ERROR,
                        ChatContentSupport.errorTip(error));
            }
        };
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
        archiveFailure(chatId, userMessage, meta, status, null);
    }

    /**
     * 归档一轮「没成」的话 —— <b>把失败原因也存进去</b>。
     *
     * <p>⚠️ <b>为什么失败原因要存</b>:失败轮次的正文是空的(模型压根没答出来),
     * 只存一个空字符串的话,用户刷新页面只会看到一个<b>空气泡</b> ——
     * 既不知道刚才发生了什么,也不知道该不该点「重新生成」。
     * 存进去之后,刷新页面看到的就跟当时屏幕上看到的一致。
     *
     * <p>⚠️ <b>这段文字不会进模型的上下文</b>:记忆那侧只收成功轮次
     * ({@code CassandraMemoryStore}),失败轮次压根不写记忆 —— 模型不会看到
     * 「上一轮我被内容安全拦了」这种莫名其妙的对话。
     *
     * @param chatId      会话 ID
     * @param userMessage 本轮的用户提问
     * @param meta        模型名 / token / 有没有联网搜索
     * @param status      见 {@code ChatSessionService.STATUS_*}
     * @param reason      失败原因(能给用户看的一句话);null = 不记
     */
    public void archiveFailure(String chatId, String userMessage, TurnMeta meta, String status, String reason) {
        // 失败轮次没有正文;记忆那侧自己会跳过(只收成功轮次),归档这侧照收(要留痕)
        this.turnRecorder.record(new TurnRecord(chatId, userMessage,
                (reason == null) ? "" : reason,
                (meta == null) ? TurnMeta.empty() : meta, status));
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
