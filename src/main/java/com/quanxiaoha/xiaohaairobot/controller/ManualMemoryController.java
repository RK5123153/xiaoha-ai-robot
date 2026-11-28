package com.quanxiaoha.xiaohaairobot.controller;

import com.quanxiaoha.xiaohaairobot.config.ChatClientConfig;
import com.quanxiaoha.xiaohaairobot.config.SseProperties;
import com.quanxiaoha.xiaohaairobot.config.ChatModelRouter;
import com.quanxiaoha.xiaohaairobot.config.ChatModelRouter.Resolved;
import com.quanxiaoha.xiaohaairobot.config.ChatRetryProperties;
import com.quanxiaoha.xiaohaairobot.config.ManualChatMemoryStore;
import com.quanxiaoha.xiaohaairobot.support.ChatContentSupport;
import com.quanxiaoha.xiaohaairobot.support.PromptSupport;
import com.quanxiaoha.xiaohaairobot.support.SseChatSupport;
import com.quanxiaoha.xiaohaairobot.support.StreamAnswerLogger;
import com.quanxiaoha.xiaohaairobot.support.LogSupport;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.annotation.Resource;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.ai.chat.messages.Message;
import org.springframework.ai.chat.messages.SystemMessage;
import org.springframework.ai.chat.messages.UserMessage;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.prompt.Prompt;
import org.springframework.http.MediaType;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 手写聊天记忆 —— 自己维护 {@code Map<chatId, List<Message>>},不依赖 Spring AI 的 {@code ChatMemory}。
 *
 * <p>⚠️ 取正文不能用 {@code getResult()}:开着深度思考时第一个 Generation 是思考草稿、最后一个才是正文,统一用 {@link ChatContentSupport#extractAnswer} 取最后一个;历史靠滑动窗口 + 会话数 LRU 上限,防止上下文撑爆。
 */
@RestController
@RequestMapping("/v4/ai")
@Tag(name = "对话 · 手写聊天记忆", description = "/v4/ai/** —— 手写 Map<chatId, List<Message>> 实现记忆,内存版,重启即丢")
public class ManualMemoryController {

    /** SSE 超时配置(app.sse.timeout-ms) */
    @Resource
    private SseProperties sseProps;

    /** 重试配置(app.chat-retry.*)—— 厂商挂起这一轮时自动重试 */
    @Resource
    private ChatRetryProperties retryProps;

    private static final Logger log = LoggerFactory.getLogger(ManualMemoryController.class);

    /** 手写版聊天记忆仓库(纯内存) */
    @Resource
    private ManualChatMemoryStore memoryStore;

    /** 模型路由:把 {@code ?model=} 解析成 (provider, 模型 ID) */
    @Resource
    private ChatModelRouter router;


    /**
     * 普通对话 —— 手写版聊天记忆的完整流程(取历史 → 拼 Prompt → 调模型 → 写回一轮)。
     *
     * <p>⚠️ 第 4 步在<b>模型调用成功之后</b>才做:调失败就什么都不写,避免历史里留下一个「问了一半」的提问。
     *
     * @param message 本轮用户提问
     * @param chatId  对话唯一标识 —— 相同 chatId 共享历史,不同 chatId 互不干扰
     * @param system  系统角色(可选):不传用全局默认身份;只对本次请求生效,不进历史
     * @param model   模型标识(可选),与 /ai/** 同一套路由规则
     */
    @GetMapping("/generate")
    public String generate(
            @RequestParam(value = "message", defaultValue = "你是谁？") String message,
            @RequestParam(value = "chatId") String chatId,
            @RequestParam(value = "system", defaultValue = "") String system,
            @RequestParam(value = "model", defaultValue = "") String model) {
        Resolved r = router.resolve(model);
        log.info("[v4-sync] provider={} model={} chatId={} message='{}'",
                r.provider(), r.model(), chatId, LogSupport.abbr(message));
        ChatModel chatModel = router.chatModelOf(r);

        Prompt prompt = buildPrompt(chatId, message, system);
        ChatResponse response = chatModel.call(prompt);

        StreamAnswerLogger.logComplete(response);

        // ⚠️ 取正文要用「最后一个 Generation」,不是 getResult()(那是思考草稿)
        String answer = ChatContentSupport.requireAnswer(response);

        // 调通了才写回:用户提问 + 助手正文,成对存
        memoryStore.appendTurn(chatId, message, answer);
        return answer;
    }

    /**
     * 流式对话 —— 手写版记忆 + SSE 输出。
     *
     * <p>要等流<b>正常结束</b>才能把完整正文存进记忆(中途断开的半截回答不入库);事件协议与其他路径一致(正文 {@code event: message}、思考链 {@code event: thinking}、补发 {@code event: error},data 都是 JSON 信封 {@code {"v":"..."}})。
     */
    @GetMapping(value = "/generateStream", produces = MediaType.TEXT_EVENT_STREAM_VALUE)
    public SseEmitter generateStream(
            @RequestParam(value = "message", defaultValue = "你是谁？") String message,
            @RequestParam(value = "chatId") String chatId,
            @RequestParam(value = "system", defaultValue = "") String system,
            @RequestParam(value = "model", defaultValue = "") String model) {
        Resolved r = router.resolve(model);
        log.info("[v4-stream] provider={} model={} chatId={} message='{}'",
                r.provider(), r.model(), chatId, LogSupport.abbr(message));
        ChatModel chatModel = router.chatModelOf(r);

        Prompt prompt = buildPrompt(chatId, message, system);

        // 整条流的总时限(app.sse.timeout-ms,默认 5 分钟)
        return SseChatSupport.stream(chatModel, prompt, sseProps.getTimeoutMs(),
                retryProps.getPauseTurnAttempts(),
                // 流正常结束 → 正文完整了,写回这一轮
                answer -> memoryStore.appendTurn(chatId, message, answer),
                // 一条正文都没有 → 不写回(别把「思考」当成助手回复存进去)
                (reason, attempts) -> log.warn("[v4-stream] 没有正文输出,chatId={} finishReason={} 试了 {} 次 → {}",
                        chatId, reason, attempts, ChatContentSupport.emptyAnswerTip(reason, attempts)));
    }

    /**
     * 拼 Prompt —— 把系统角色 + 历史消息 + 本轮提问拼成一次请求(助手角色的历史是多轮连贯的关键)。
     */
    private Prompt buildPrompt(String chatId, String message, String system) {
        List<Message> promptMessages = new ArrayList<>();
        // 系统角色:每次请求都带上,但不存进历史(它是请求级参数,不是对话内容)
        promptMessages.add(new SystemMessage(ChatClientConfig.composeSystem(system)));
        promptMessages.addAll(memoryStore.history(chatId));
        // 本轮提问:只进 Prompt,等模型答完再跟回复一起入库
        promptMessages.add(new UserMessage(message));
        return new Prompt(promptMessages);
    }

    // ────────────────────────── 记忆仓库的「可视化」 ──────────────────────────
    // 做成接口,不用打断点也能看历史。

    /**
     * 全部会话的概览。
     */
    @GetMapping("/chats")
    public List<Map<String, Object>> chats() {
        List<Map<String, Object>> out = new ArrayList<>();
        for (ManualChatMemoryStore.Snapshot s : memoryStore.snapshots()) {
            Map<String, Object> item = new LinkedHashMap<>();
            item.put("chatId", s.chatId());
            item.put("messageCount", s.messageCount());
            item.put("turnCount", s.turnCount());
            item.put("updatedAt", s.updatedAt());
            out.add(item);
        }
        return out;
    }

    /**
     * 查看某个会话的完整聊天记录 —— 每条消息带角色和类型,顺序就是发送顺序:[u1,a1,u2,a2,…]。
     */
    @GetMapping("/chats/{chatId}")
    public List<Map<String, Object>> chatHistory(@PathVariable String chatId) {
        List<Message> messages = memoryStore.history(chatId);
        List<Map<String, Object>> out = new ArrayList<>(messages.size());
        int turn = 0;
        for (Message m : messages) {
            String role = PromptSupport.roleOf(m);
            if ("user".equals(role)) {
                turn++;
            }
            Map<String, Object> item = new LinkedHashMap<>();
            item.put("role", role);
            item.put("messageType", PromptSupport.typeOf(m));
            item.put("content", PromptSupport.textOf(m));
            // user 那条给 turn=0,assistant 那条给当前轮次(前端把点赞/点踩关联到具体某条回答)
            item.put("turn", "assistant".equals(role) ? turn : 0);
            out.add(item);
        }
        return out;
    }

    /**
     * 清空某个会话(释放内存)—— 内存版没有持久化,删了就是真没了;
     * 需要保留历史的业务请用 /v2/ai/**(Cassandra 版,重启不丢)。
     */
    @DeleteMapping("/chats/{chatId}")
    public Map<String, Object> clearChat(@PathVariable String chatId) {
        boolean existed = memoryStore.clear(chatId);
        log.info("[v4-memory] 清空会话 chatId={} existed={}", chatId, existed);
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("chatId", chatId);
        out.put("cleared", existed);
        out.put("conversationCount", memoryStore.conversationCount());
        return out;
    }

}
