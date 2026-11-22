package com.quanxiaoha.xiaohaairobot.support;

import com.quanxiaoha.xiaohaairobot.config.ChatClientConfig;
import com.quanxiaoha.xiaohaairobot.config.SseProperties;
import com.quanxiaoha.xiaohaairobot.config.ToolProperties;
import com.quanxiaoha.xiaohaairobot.tools.ToolCallBudget;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.ai.chat.client.ChatClient;
import org.springframework.ai.chat.memory.ChatMemory;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.messages.Message;
import org.springframework.ai.chat.messages.UserMessage;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.stereotype.Component;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import java.util.List;

/**
 * 聊天管线 —— 组装请求、跑模型、回写记忆,SSE 输出。
 *
 * <p><b>为什么抽出来</b>:本来这些逻辑都在 {@code ChatClientController} 里,
 * 后来要加「专门用 MCP 工具的对话」这个入口(/mcp/ai/**),
 * 如果照抄一遍,记忆怎么管、思考链怎么分流、SSE 怎么推就都有两份 ——
 * 改一处忘另一处,行为必然漂移(本项目已经吃过一次亏:思考链分流、max_tokens 兜底
 * 提示都是复制粘贴出来的)。抽到这里,两个入口共用同一套,行为天然一致。
 *
 * <p><b>记忆策略</b>(两个入口都一样):读历史 → 跑模型 → <b>只回写正文</b>。
 * 思考链不写进记忆 —— 开着 extended thinking 时,Anthropic 协议会把思考草稿
 * 和正文放在同一批 Generation 里,写进记忆等于让模型下一轮看着自己的英文草稿继续说英文。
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

    public ChatSupport(ChatClient chatClient, ChatMemory chatMemory, SseProperties sseProps, ToolProperties toolProps) {
        this.chatClient = chatClient;
        this.chatMemory = chatMemory;
        this.sseProps = sseProps;
        this.toolProps = toolProps;
    }

    /** 读历史对话;chatId 不存在时返回空列表 */
    public List<Message> history(String chatId) {
        List<Message> history = chatMemory.get(chatId);
        return (history == null) ? List.of() : history;
    }

    /**
     * 写回记忆:只写「本轮提问 + 本轮正文」,思考链永不落盘。
     */
    public void remember(String chatId, String userMessage, String assistantAnswer) {
        chatMemory.add(chatId, List.of(
                new UserMessage(userMessage),
                new AssistantMessage(assistantAnswer)));
    }

    /**
     * 组装本次请求的 spec —— 消息的<b>角色</b>在这一步定下来。
     *
     * <p>Spring AI 的 ChatClient 会把 spec 拼成一条 Prompt,顺序固定:
     * <pre>
     *   [system 消息] + [messages(...) 里的历史] + [user 本轮提问]
     * </pre>
     *
     * @param history 历史对话(记忆里存的只有干净的正文)
     * @param system  本次请求的系统角色(空 → 用全局默认身份)
     * @param message 本轮用户提问
     * @param tools   要启用的工具(空 = 不启用,模型就是普通聊天)
     */
    public ChatClient.ChatClientRequestSpec spec(List<Message> history, String system, String message,
                                                 List<Object> tools) {
        ChatClient.ChatClientRequestSpec spec = chatClient.prompt()
                .messages(history)                        // 历史对话(记忆里存的只有干净的正文)
                .system(ChatClientConfig.composeSystem(system)) // 系统角色:定行为与输出格式
                .user(message)                            // 本轮用户消息
                // 工具调用预算:每次请求一个新的计数(见 ToolCallBudget 的说明)
                .toolContext(ToolCallBudget.newContext(toolProps.getMaxCallsPerRequest(),
                        toolProps.getMaxToolCallMillis()));

        // ⚠️ tools 一个都不开时**不要**调 .tools(...):
        //    虽然传空数组也无害,但少一次无谓的分支,行为也更直白 —— 不传就是「模型看不到任何工具」。
        if (tools != null && !tools.isEmpty()) {
            spec.tools(tools.toArray());
        }
        return spec;
    }

    /**
     * 同步对话:一次性返回正文。
     *
     * @return 正文(模型没吐出正文时抛 500,把原因说清楚)
     */
    public String call(List<Message> history, String system, String message, List<Object> tools) {
        ChatResponse cr = spec(history, system, message, tools).call().chatResponse();
        // 正文取 getResults() 的最后一个(Anthropic 非流式下正文 Generation 排在最后)
        return ChatContentSupport.requireAnswer(cr);
    }

    /**
     * 流式对话:SSE 输出,浏览器 EventSource / 前端 fetch+ReadableStream 都能消费。
     *
     * <p>事件分流(正文 / thinking / error)由 {@link SseChatSupport} 统一处理,
     * 回调里只拿到「正文」,思考链不会流进记忆。
     *
     * <p>⚠️ 这里用 ChatClient 的 spec(不是 ChatModel):要从 .content() 改成 .chatResponse(),
     * 才能拿到 metadata 做 thinking 分流 —— 所以走 pump() 而不是 stream() 便捷方法。
     *
     * @param chatId 会话 ID(流结束后把正文写回它的记忆)
     */
    public SseEmitter stream(List<Message> history, String system, String message, List<Object> tools, String chatId) {
        // 整条流的总时限(app.sse-timeout-ms,默认 5 分钟)
        SseEmitter emitter = new SseEmitter(sseProps.getTimeoutMs());

        SseChatSupport.pump(
                spec(history, system, message, tools).stream().chatResponse(),
                emitter,
                // 流正常结束 → 只把正文写回记忆
                answer -> remember(chatId, message, answer),
                // 一条正文都没有 → 记日志(前端已经收到 error 事件了)
                reason -> log.warn("[stream] 没有正文输出,chatId={} finishReason={} → {}",
                        chatId, reason, ChatContentSupport.emptyAnswerTip(reason)));

        return emitter;
    }
}
