package com.quanxiaoha.xiaohaairobot.controller;

import com.quanxiaoha.xiaohaairobot.config.ChatClientConfig;
import com.quanxiaoha.xiaohaairobot.config.ChatModelRouter;
import com.quanxiaoha.xiaohaairobot.config.ChatModelRouter.Resolved;
import com.quanxiaoha.xiaohaairobot.config.ManualChatMemoryStore;
import com.quanxiaoha.xiaohaairobot.support.ChatContentSupport;
import com.quanxiaoha.xiaohaairobot.support.PromptSupport;
import com.quanxiaoha.xiaohaairobot.support.SseChatSupport;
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
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 手写聊天记忆 —— <b>不依赖</b> Spring AI 的 {@code ChatMemory},自己维护一份
 * {@code Map<chatId, List<Message>>}。
 *
 * <p><b>为什么大模型没有记忆</b>:模型是无状态的,每次请求都是一张白纸。
 * 想让它「记得」上一轮说了什么,唯一的办法就是<b>每次都把之前的聊天记录一起发过去</b>。
 * 聊天记忆的本质,就是把「历史消息」攒起来 + 每次请求带上。
 *
 * <p><b>为什么「助手角色」消息是关键</b>:历史里只有用户提问是不够的 ——
 * 模型看到「用户问了 A」但没看到回答,会自己脑补一个回答继续往下推,
 * 多轮对话就接不上了。所以每一轮必须成对存:<b>用户提问 + 助手回复</b>。
 *
 * <p><b>本路径与 /v2/ai/** 的区别</b>:
 * <table border="1">
 *   <caption>两条记忆路径对比</caption>
 *   <tr><th>维度</th><th>/v2/ai/**(生产用这条)</th><th>/v4/ai/**(本类,看底层)</th></tr>
 *   <tr><td>存储</td><td>{@code CassandraChatMemoryRepository} —— 落库,重启不丢</td>
 *       <td>{@code ManualChatMemoryStore} —— 纯内存,<b>重启即丢</b></td></tr>
 *   <tr><td>窗口</td><td>{@code MessageWindowChatMemory},50 条</td>
 *       <td>自己实现的滑动窗口,{@code app.manual-memory.max-messages}</td></tr>
 *   <tr><td>入口</td><td>ChatClient(自动拼历史)</td>
 *       <td>ChatModel(自己拼 Prompt,历史从哪来一目了然)</td></tr>
 *   <tr><td>用途</td><td>真实业务</td><td>教学 / 排查「记忆到底存了啥」</td></tr>
 * </table>
 *
 * <p><b>用法</b>:
 * <pre>
 *   第一次:GET /v4/ai/generate?message=请你扮演一名客服&amp;chatId=1
 *   第二次:GET /v4/ai/generate?message=你是谁&amp;chatId=1        ← 会记得「我是客服」
 *   看记录:GET /v4/ai/chats/1
 * </pre>
 *
 * <p>⚠️ <b>两个必须知道的坑</b>(教程版代码里就有,这里都绕开了):
 * <ol>
 *   <li><b>取正文不能用 {@code getResult()}</b>:开着深度思考时,响应里第一个 Generation 是「思考」、
 *       最后一个才是「正文」。{@code getResult().getOutput().getText()} 拿到的是<b>思考草稿</b> ——
 *       存进记忆之后,下一轮模型就会跟着英文推理流说话。项目里统一用
 *       {@link ChatContentSupport#extractAnswer} 取(取最后一个 Generation)。</li>
 *   <li><b>历史无限增长</b>:每轮都往 list 里塞,聊得越久每次请求塞给模型的 token 越多,
 *       迟早撑爆上下文。这里加了滑动窗口 + 会话数 LRU 上限。</li>
 * </ol>
 */
@RestController
@RequestMapping("/v4/ai")
@Tag(name = "对话 · 手写聊天记忆", description = "/v4/ai/** —— 手写 Map<chatId, List<Message>> 实现记忆,内存版,重启即丢")
public class ManualMemoryController {

    private static final Logger log = LoggerFactory.getLogger(ManualMemoryController.class);

    /** 手写版聊天记忆仓库(纯内存) */
    @Resource
    private ManualChatMemoryStore memoryStore;

    /** 模型路由:把 {@code ?model=} 解析成 (provider, 模型 ID) */
    @Resource
    private ChatModelRouter router;

    /**
     * SSE 整条流的超时(毫秒),来自 {@code app.sse-timeout-ms}。
     */
    @Value("${app.sse-timeout-ms:300000}")
    private long sseTimeoutMs;

    /**
     * 普通对话 —— 手写版聊天记忆的完整流程。
     *
     * <p>四步:
     * <ol>
     *   <li><b>取历史</b>:按 chatId 从仓库里翻出这个会话之前所有的消息</li>
     *   <li><b>拼 Prompt</b>:{@code [系统角色] + [历史消息] + [本轮用户提问]}</li>
     *   <li><b>调模型</b>:{@code chatModel.call(prompt)}</li>
     *   <li><b>写回一轮</b>:把「本轮提问 + 助手回复」成对存进仓库</li>
     * </ol>
     *
     * <p>注意第 4 步在<b>模型调用成功之后</b>才做:调失败就什么都不写,
     * 避免历史里留下一个「问了一半」的提问。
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
                r.provider(), r.model(), chatId, abbr(message));
        ChatModel chatModel = router.chatModelOf(r);

        Prompt prompt = buildPrompt(chatId, message, system);
        ChatResponse response = chatModel.call(prompt);

        // ⚠️ 取正文要用「最后一个 Generation」,不是 getResult()(那是思考草稿)
        String answer = ChatContentSupport.extractAnswer(response);
        if (answer.isBlank()) {
            String reason = ChatContentSupport.extractFinishReason(response);
            log.warn("[v4-sync] 没有正文输出,chatId={} finishReason={}", chatId, reason);
            throw new ResponseStatusException(HttpStatus.INTERNAL_SERVER_ERROR,
                    ChatContentSupport.emptyAnswerTip(reason));
        }

        // 调通了才写回:用户提问 + 助手正文,成对存
        memoryStore.appendTurn(chatId, message, answer);
        return answer;
    }

    /**
     * 流式对话 —— 手写版记忆 + SSE 输出。
     *
     * <p>和同步版唯一的区别:助手回复是一段段吐出来的,
     * 所以要等流<b>正常结束</b>才能把完整正文存进记忆(中途断开的半截回答不入库)。
     *
     * <p>事件协议与其他路径一致:正文 {@code event: message}、思考链 {@code event: thinking}、
     * 没吐出正文时补发 {@code event: error},data 都是 JSON 信封 {@code {"v":"..."}}。
     */
    @GetMapping(value = "/generateStream", produces = MediaType.TEXT_EVENT_STREAM_VALUE)
    public SseEmitter generateStream(
            @RequestParam(value = "message", defaultValue = "你是谁？") String message,
            @RequestParam(value = "chatId") String chatId,
            @RequestParam(value = "system", defaultValue = "") String system,
            @RequestParam(value = "model", defaultValue = "") String model) {
        Resolved r = router.resolve(model);
        log.info("[v4-stream] provider={} model={} chatId={} message='{}'",
                r.provider(), r.model(), chatId, abbr(message));
        ChatModel chatModel = router.chatModelOf(r);

        Prompt prompt = buildPrompt(chatId, message, system);

        // 整条流的总时限(app.sse-timeout-ms,默认 5 分钟)
        SseEmitter emitter = new SseEmitter(sseTimeoutMs);

        SseChatSupport.pump(chatModel.stream(prompt), emitter,
                // 流正常结束 → 正文完整了,写回这一轮
                answer -> memoryStore.appendTurn(chatId, message, answer),
                // 一条正文都没有 → 不写回(别把「思考」当成助手回复存进去)
                reason -> log.warn("[v4-stream] 没有正文输出,chatId={} finishReason={}",
                        chatId, reason));

        return emitter;
    }

    /**
     * 拼 Prompt —— <b>记忆是怎么「喂」给模型的,全在这一行</b>。
     *
     * <pre>
     *   [SystemMessage] 系统角色:定身份与输出格式(请求级,不进历史)
     *   [UserMessage]   第 1 轮的用户提问
     *   [AssistantMessage] 第 1 轮的助手回复   ← 助手角色,多轮连贯的关键
     *   [UserMessage]   第 2 轮的用户提问
     *   [AssistantMessage] 第 2 轮的助手回复
     *   [UserMessage]   本轮的用户提问
     * </pre>
     *
     * <p>模型是无状态的,它「记得」上一轮,全靠上面这些消息被一起发过去。
     */
    private Prompt buildPrompt(String chatId, String message, String system) {
        List<Message> promptMessages = new ArrayList<>();
        // 系统角色:每次请求都带上,但不存进历史(它是请求级参数,不是对话内容)
        promptMessages.add(new SystemMessage(ChatClientConfig.composeSystem(system)));
        // 历史对话:用户角色 / 助手角色交替
        promptMessages.addAll(memoryStore.history(chatId));
        // 本轮提问:只进 Prompt,等模型答完再跟回复一起入库
        promptMessages.add(new UserMessage(message));
        return new Prompt(promptMessages);
    }

    // ────────────────────────── 记忆仓库的「可视化」 ──────────────────────────
    // 教程里让人「Debug 一下 chatMemoryStore 字典,看看聊天历史记录下来了没有」——
    // 这里直接做成接口,不用打断点也能看。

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
     * 查看某个会话的完整聊天记录 —— 每条消息带角色和类型。
     *
     * <p>返回的顺序就是发送顺序:[u1,a1,u2,a2,…]。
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
     * 清空某个会话(释放内存)。
     *
     * <p>内存版记忆没有「持久化」这回事,删了就是真没了 ——
     * 需要保留历史的业务请用 /v2/ai/**(落盘版)。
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

    /** 日志里 message 太长容易刷屏,32 字符截断 */
    private static String abbr(String s) {
        if (s == null) return "";
        return s.length() <= 32 ? s : s.substring(0, 32) + "...";
    }
}
