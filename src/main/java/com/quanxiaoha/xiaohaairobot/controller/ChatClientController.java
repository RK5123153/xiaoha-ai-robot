package com.quanxiaoha.xiaohaairobot.controller;

import com.quanxiaoha.xiaohaairobot.config.ChatClientConfig;
import com.quanxiaoha.xiaohaairobot.config.ChatMemoryOperations;
import com.quanxiaoha.xiaohaairobot.config.FeedbackRepository;
import com.quanxiaoha.xiaohaairobot.support.ChatContentSupport;
import com.quanxiaoha.xiaohaairobot.support.ChatSupport;
import com.quanxiaoha.xiaohaairobot.support.PromptSupport;
import com.quanxiaoha.xiaohaairobot.config.ToolProperties;
import com.quanxiaoha.xiaohaairobot.tools.ToolCallBudget;
import com.quanxiaoha.xiaohaairobot.tools.ToolRegistry;
import com.quanxiaoha.xiaohaairobot.tools.ToolRegistry.ToolInfo;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.annotation.Resource;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.ai.chat.messages.AbstractMessage;
import org.springframework.ai.chat.messages.Message;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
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
 * ChatClient 入口 —— Spring AI 的高层门面写法,带会话记忆、工具调用、回滚与反馈。
 *
 * <p><b>事件分流</b>:正文 {@code event: message}、思考链 {@code event: thinking}、错误 {@code event: error};data 统一是 JSON 信封 {@code {"v":"分片原文"}}(见 {@code StreamPayload}),前端 {@code parseChunkPayload} 新旧格式都认。
 * <p><b>记忆里不写思考链</b>:不用内置 {@code MessageChatMemoryAdvisor}(它会把思考 Generation 也写进记忆,导致模型自我强化用英文思考),改为显式只写「用户提问 + 助手正文」(实现见 {@link ChatSupport},{@code /mcp/ai/**} 复用同一套)。
 */
@RestController
@RequestMapping("/v2/ai")
@Tag(name = "对话 · ChatClient + 会话记忆", description = "/v2/ai/** —— 带记忆的对话、工具调用(Tool Calling)、回滚、历史查询、点赞点踩")
public class ChatClientController {

    private static final Logger log = LoggerFactory.getLogger(ChatClientController.class);

    /**
     * 聊天管线(组装请求 / 跑模型 / 回写记忆 / SSE 输出)——
     * 抽出来是为了让 {@code /mcp/ai/**} 复用同一套逻辑,复制一份迟早漂移。
     */
    @Resource
    private ChatSupport chatSupport;

    /**
     * 记忆仓库(直接操作存储,做记忆的精确增删)—— 分工:{@code chatMemory} 负责「读历史 + 写回正文」,
     * 本字段负责「精确改存储」(回滚最后一轮);MessageWindowChatMemory 没有内存缓存,直接改存储是安全的。
     */
    @Resource
    private ChatMemoryOperations memoryOps;

    /** 点赞/点踩的落盘仓库 */
    @Resource
    private FeedbackRepository feedbackRepository;

    /** 工具注册表 —— 把 {@code ?tools=xxx} 解析成真正要交给模型的工具 */
    @Resource
    private ToolRegistry toolRegistry;

    /** 工具相关配置(默认开启哪些工具、单次请求最多调几次) */
    @Resource
    private ToolProperties toolProps;


    /**
     * 普通对话:一次性返回结果
     *
     * @param chatId 对话 ID;相同 ID 共享历史,不同 ID 互不干扰;缺省落 "default",上线建议改必填并用 UUID/用户 ID
     * @param system 系统角色(可选):不传用全局默认身份,传了则本次请求临时换一套角色(只对本次生效,不写进记忆)
     * @param tools  要启用的工具(可选):逗号分隔的短名,{@code all} = 全开,{@code none} = 全关;不传 = 用配置的默认工具(app.tools.default-tools)
     */
    @GetMapping("/generate")
    public String generate(
            @RequestParam(value = "message", defaultValue = "现在是什么模型") String message,
            @RequestParam(value = "chatId", defaultValue = "default") String chatId,
            @RequestParam(value = "system", defaultValue = "") String system,
            @RequestParam(value = "tools", defaultValue = "") String tools) {
        List<Message> history = chatSupport.history(chatId);

        // 正文为空 = 思考链把 max_tokens 吃光了(stop_reason=max_tokens),
        // 这种情况下直接报错说清楚(前端只能看到空气泡)。
        String answer = chatSupport.call(history, system, message, toolRegistry.resolve(tools));

        // 只回写正文,不把思考链写进记忆
        chatSupport.remember(chatId, message, answer);
        return answer;
    }

    /**
     * 流式对话:SSE 输出,浏览器 EventSource / 前端 fetch+ReadableStream 都能消费。
     *
     * <p>⚠️ 思考内容的位置按协议不同:Anthropic 模块(minimax 走这条)直接放进 {@code AssistantMessage.content} 并在 metadata 打 {@code {"thinking": true}};OpenAI 协议(deepseek 等)放在 {@code metadata["reasoningContent"]} —— 按这两个约定分流,避免思考草稿污染正文。
     *
     * @param system 系统角色(可选):不传用全局默认身份,传了则本次请求临时换一套角色(只对本次生效,不写进记忆)
     * @param tools  要启用的工具(可选):逗号分隔的短名,{@code all} = 全开,{@code none} = 全关;不传 = 用配置的默认工具(app.tools.default-tools)
     */
    @GetMapping(value = "/generateStream", produces = MediaType.TEXT_EVENT_STREAM_VALUE)
    public SseEmitter generateStream(
            @RequestParam(value = "message", defaultValue = "现在是什么模型") String message,
            @RequestParam(value = "chatId", defaultValue = "default") String chatId,
            @RequestParam(value = "system", defaultValue = "") String system,
            @RequestParam(value = "tools", defaultValue = "") String tools) {
        List<Message> history = chatSupport.history(chatId);
        return chatSupport.stream(history, system, message, toolRegistry.resolve(tools), chatId);
    }

    /**
     * 可用的工具清单 —— {@code ?tools=} 参数的取值范围。
     *
     * <p>工具按需开启:不在 {@code ?tools=} 里点名的工具不会发给模型(工具定义要占 token,开多了模型还会动不动就调)。
     */
    @GetMapping("/tools")
    public List<ToolRegistry.ToolInfo> tools() {
        return toolRegistry.describe();
    }

    // ────────────────────────── 消息操作栏配套接口 ──────────────────────────
    // ⚠️ 安全:这几个接口目前是裸的,任何人拿到 chatId 就能读别人的会话历史;
    //    生产环境必须加鉴权(至少校验 chatId 的归属)—— UUID 只能算"不好猜",不能算访问控制。

    /**
     * 回滚最后一轮记忆 —— 前端「重新生成」按钮的前置动作(2xx 后前端才重发同一个提问)。
     *
     * <p>只删最后一轮,前面的上下文留着;返回非 2xx 时前端放弃重新生成,避免模型带着上一版答案重答、记忆被写脏。
     *
     * @param chatId 对话 ID
     */
    @DeleteMapping("/chats/{chatId}/last-turn")
    public Map<String, Object> rollbackLastTurn(@PathVariable String chatId) {
        int deleted = memoryOps.deleteLastTurn(chatId);
        log.info("[memory] 回滚最后一轮 chatId={} deletedMessages={}", chatId, deleted);
        return Map.of("chatId", chatId, "deletedMessages", deleted);
    }

    /**
     * 查某个会话的历史消息 —— 前端「分享链接」和「刷新页面恢复对话」用。
     *
     * <p>顺序与记忆库里存的一致:[u1,a1,u2,a2,…];{@code turn} = 第 k 条 user + 第 k 条 assistant,assistant 那条带当前轮次(user 固定 0),前端用它把点赞/点踩关联到具体某条回答;每条还带 {@code messageType}(Spring AI 的 MessageType 枚举名),排查时对日志更直观。
     *
     * @param chatId 对话 ID
     */
    @GetMapping("/chats/{chatId}")
    public List<Map<String, Object>> chatHistory(@PathVariable String chatId) {
        List<Message> messages = memoryOps.findByConversationId(chatId);
        List<Map<String, Object>> out = new ArrayList<>(messages.size());
        int turn = 0;
        for (Message m : messages) {
            // ⚠️ 用 PromptSupport 取 role/text —— 和 /v4/ai/** 同一套实现;
            //    自己写 instanceof 三元判断会把 TOOL 消息归成 "system",强转 AbstractMessage 还会 ClassCastException。
            String role = PromptSupport.roleOf(m);
            if ("user".equals(role)) turn++;
            Map<String, Object> item = new LinkedHashMap<>();
            item.put("role", role);
            item.put("messageType", PromptSupport.typeOf(m));
            item.put("content", PromptSupport.textOf(m));
            // user 那条给 turn=0,assistant 那条给当前轮次 —— 前端按 role 取用
            item.put("turn", "assistant".equals(role) ? turn : 0);
            out.add(item);
        }
        return out;
    }

    /**
     * 点赞/点踩上报 —— 前端只上报「点了」,统计按「同一 chatId + turnIndex 的最后一条记录为准」。
     *
     * <p>前端会吞掉本接口的失败,所以出错不要抛 5xx,记日志返回 200 更合适。
     */
    @PostMapping("/feedback")
    public Map<String, Object> feedback(@RequestBody Map<String, Object> body) {
        // ⚠️ 别用 String.valueOf(getOrDefault(...)):显式传 null 时会得到字符串 "null",
        //    反馈记录里会出现一个叫 "null" 的会话。
        Object chatIdRaw = body.get("chatId");
        String chatId = (chatIdRaw instanceof String s) ? s.trim() : "";
        int turnIndex = body.get("turnIndex") instanceof Number n ? n.intValue() : 0;
        String rating = String.valueOf(body.getOrDefault("rating", ""));
        if (!"up".equals(rating) && !"down".equals(rating)) {
            return Map.of("ok", false, "message", "rating 必须是 up 或 down");
        }
        try {
            feedbackRepository.append(chatId, turnIndex, rating);
        } catch (RuntimeException e) {
            log.warn("[feedback] 落盘失败 chatId={} turn={} rating={}: {}", chatId, turnIndex, rating, e.getMessage());
            return Map.of("ok", false, "message", "落盘失败");
        }
        log.info("[feedback] chatId={} turn={} rating={}", chatId, turnIndex, rating);
        return Map.of("ok", true);
    }
}
