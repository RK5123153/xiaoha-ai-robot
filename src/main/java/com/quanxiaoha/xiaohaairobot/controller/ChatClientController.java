package com.quanxiaoha.xiaohaairobot.controller;

import com.quanxiaoha.xiaohaairobot.config.ChatClientConfig;
import com.quanxiaoha.xiaohaairobot.config.SseProperties;
import com.quanxiaoha.xiaohaairobot.config.ChatMemoryOperations;
import com.quanxiaoha.xiaohaairobot.config.FeedbackRepository;
import com.quanxiaoha.xiaohaairobot.support.ChatContentSupport;
import com.quanxiaoha.xiaohaairobot.support.PromptSupport;
import com.quanxiaoha.xiaohaairobot.support.SseChatSupport;
import com.quanxiaoha.xiaohaairobot.tools.ToolRegistry;
import com.quanxiaoha.xiaohaairobot.tools.ToolRegistry.ToolInfo;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.annotation.Resource;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.ai.chat.client.ChatClient;
import org.springframework.ai.chat.memory.ChatMemory;
import org.springframework.ai.chat.messages.AbstractMessage;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.messages.Message;
import org.springframework.ai.chat.messages.UserMessage;
import org.springframework.ai.chat.model.ChatResponse;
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
 * ChatClient 入口 —— Spring AI 的高层门面写法。
 *
 * <p>和 {@link ChatController} 的对比:
 * <ul>
 *   <li>URL 前缀不一样:/ai/... 是 ChatController,/v2/ai/... 是这条。两条独立存在方便对照</li>
 *   <li>ChatController 直接拿 ChatModel,可以读 metadata(包括 M3.1-Flash 那种深度思考)</li>
 *   <li>本条用 ChatClient,写法更简短({@code chatClient.prompt().user(m).call().content()})</li>
 *   <li>底层 ChatModel 仍来自我们的 ChatModelRegistry —— 多 provider / 思维链 / 各种 alias 都能用</li>
 * </ul>
 *
 * <p><b>事件分流约定</b>(前端零改动即可正常工作):
 * <ul>
 *   <li>正文   → {@code event: message},浏览器 {@code EventSource.onmessage} 自动收到,渲染进气泡</li>
 *   <li>思考链 → {@code event: thinking},只有显式 {@code addEventListener('thinking', ...)} 才收得到;
 *       不监听就自动忽略,不会污染气泡</li>
 *   <li>错误   → {@code event: error},模型没吐出正文时(如思考链把 max_tokens 吃光)补发,
 *       data 是中文原因说明;前端 {@code addEventListener('error', ...)} 可选监听</li>
 * </ul>
 *
 * <p><b>data 的格式是 JSON 信封</b>:{@code {"v":"分片原文"}}(见 {@code StreamPayload})。
 * 三种事件的 data 统一是这个格式 —— 前端 {@code parseChunkPayload} 新旧格式都认,
 * 所以前后端可以任意顺序上线。别再往信封外面补前置空格,那会让正文里真的多一个空格。
 *
 * <p><b>记忆策略(为什么不用 MessageChatMemoryAdvisor)</b>:
 * {@code MessageChatMemoryAdvisor.after()} 会把响应的<b>所有 Generation</b> 无差别写进 ChatMemory。
 * Anthropic 协议(minimax)开启 extended thinking 后,响应里既有「思考 Generation」也有「正文 Generation」,
 * 于是英文思考草稿被当成助手消息落盘 → 下一轮模型看到"上一条助手回复是大段英文推理",跟着用英文思考、
 * 英文作答,形成自我强化。所以这里<b>不用内置 advisor</b>,改为显式管理记忆:
 * <ul>
 *   <li>读历史:{@code chatMemory.get(chatId)} → {@code .messages(history)}</li>
 *   <li>写回:{@code chatMemory.add(chatId, [user 本轮提问, assistant 本轮【正文】])}</li>
 * </ul>
 * 记忆里因此永远只有干净的正文对话,换任何模型都不会复发。
 *
 * <p><b>系统角色可以按请求动态指定</b>:{@code ?system=...} 就是教程里
 * {@code chatClient.prompt().system("...")} 那一行 —— 不传用全局默认身份,
 * 传了则<b>本次请求</b>临时换一套角色(输出格式规则保留,详见 {@link ChatClientConfig#composeSystem})。
 * ⚠️ 这个角色只对本次请求生效,<b>不会写进记忆</b>:记忆里只有「用户提问 + 助手正文」,
 * 下一轮如果还想用这个角色,前端继续带上 system 参数即可。
 *
 * <p><b>工具调用(Tool Calling)</b>:{@code ?tools=datetime,weather} 就是教程里
 * {@code chatClient.prompt().tools(...)} 那一行。流程由 Spring AI 2.0 的
 * {@code ToolCallingAdvisor} 自动完成:模型决定调用工具 → Spring 执行工具 →
 * 把结果回灌给模型 → 模型据此作答。<b>模型必须支持 tool calling</b>
 * (本项目默认的 minimax:M3 支持,实测可用)。
 * <ul>
 *   <li>工具清单:{@code GET /v2/ai/tools}</li>
 *   <li>不传 {@code ?tools=} → 用配置的默认工具({@code app.tools.default-tools},
 *       默认 {@code datetime})—— 所以前端<b>不用改</b>,问「今天是几号」就能答对</li>
 *   <li>{@code ?tools=amap} → 高德地图 MCP Server 的工具(天气 / IP 定位 / 周边搜索 / 路线规划……)</li>
 *   <li>{@code ?tools=none} → 本次请求一个工具都不开(纯聊天)</li>
 *   <li>开了工具之后,「工具调用过程」不会出现在 SSE 里(前端只看到最终答案),
 *       工具被调用的细节打在服务端日志([tool] 开头)</li>
 * </ul>
 *
 * 调用示例:
 * <ul>
 *   <li>普通(无记忆) http://localhost:8080/v2/ai/generate?message=用 Java 写个单例模式 (用默认 chatId="default")</li>
 *   <li>流式(无记忆) http://localhost:8080/v2/ai/generateStream?message=用 Java 写个单例模式</li>
 *   <li>多轮对话      http://localhost:8080/v2/ai/generateStream?message=你是谁&chatId=1
 *       → 同一 chatId 后续请求会自动记住上文</li>
 *   <li>临时换角色    http://localhost:8080/v2/ai/generateStream?message=你好&system=请你扮演一名客服人员</li>
 *   <li>工具调用      http://localhost:8080/v2/ai/generateStream?message=今天是几号,天气怎么样&chatId=2&tools=datetime,weather</li>
 * </ul>
 *
 * 前端 SSE 消费(EventSource):
 * <pre>
 * const es = new EventSource("http://localhost:8080/v2/ai/generateStream?message=hi&chatId=my-conv", {withCredentials: true});
 * es.onmessage = e => { chatUI.append(e.data); };                       // 正文
 * es.addEventListener('thinking', e => { console.log('思考:', e.data); }); // 思考链(可选)
 * </pre>
 */
@RestController
@RequestMapping("/v2/ai")
@Tag(name = "对话 · ChatClient + 会话记忆", description = "/v2/ai/** —— 带记忆的对话、工具调用(Tool Calling)、回滚、历史查询、点赞点踩")
public class ChatClientController {

    /** SSE 超时配置(app.sse.timeout-ms) */
    @Resource
    private SseProperties sseProps;

    private static final Logger log = LoggerFactory.getLogger(ChatClientController.class);

    @Resource
    private ChatClient chatClient;

    /** 聊天记忆 —— 由本类显式管理(只回写正文),不再依赖 MessageChatMemoryAdvisor */
    @Resource
    private ChatMemory chatMemory;

    /**
     * 记忆仓库(直接操作存储,做记忆的精确增删)。
     *
     * <p>和上面的 {@code chatMemory} 分工:
     * {@code chatMemory} 负责「读历史 + 写回正文」,{@code memoryOps} 负责「精确改存储」
     * (回滚最后一轮)。Spring AI 2.0 的 MessageWindowChatMemory 没有内存缓存,
     * 所以直接改存储是安全的。
     */
    @Resource
    private ChatMemoryOperations memoryOps;

    /** 点赞/点踩的落盘仓库 */
    @Resource
    private FeedbackRepository feedbackRepository;

    /** 工具注册表 —— 把 {@code ?tools=xxx} 解析成真正要交给模型的工具 */
    @Resource
    private ToolRegistry toolRegistry;


    /**
     * 普通对话:一次性返回结果
     *
     * @param chatId 对话 ID;相同的 ID 会共享历史,不同的 ID 互不干扰。传空或缺省时落到 "default",适合 dev 直连;
     *             上线建议改必填并做 ID 生成策略(UUID/用户 ID)
     * @param system 系统角色消息(可选):不传用全局默认身份,传了则本次请求临时换一套角色
     * @param tools  要启用的工具(可选):逗号分隔的短名,例如 {@code datetime,weather};
     *                {@code all} = 全开,{@code none} = 一个都不开;
     *                不传 = 用配置的默认工具(app.tools.default-tools)
     */
    @GetMapping("/generate")
    public String generate(
            @RequestParam(value = "message", defaultValue = "现在是什么模型") String message,
            @RequestParam(value = "chatId", defaultValue = "default") String chatId,
            @RequestParam(value = "system", defaultValue = "") String system,
            @RequestParam(value = "tools", defaultValue = "") String tools) {
        List<Message> history = loadHistory(chatId);

        ChatResponse cr = newSpec(history, system, message, toolRegistry.resolve(tools))
                .call()
                .chatResponse();

        // 正文取 getResults() 的最后一个(Anthropic 非流式下正文 Generation 排在最后)
        String answer = ChatContentSupport.requireAnswer(cr);

        // 正文为空 = 思考链把 max_tokens 吃光了(stop_reason=max_tokens)。
        // 这种情况下返回空串前端只能看到空气泡,不如直接报错说清楚。

        // 只回写正文,不把思考链写进记忆
        saveToMemory(chatId, message, answer);
        return answer;
    }

    /**
     * 流式对话:SSE 输出,浏览器 EventSource / 前端 fetch+ReadableStream 都能消费。
     *
     * <p>Spring AI 的 Anthropic 模块(minimax 走这条协议)会把「思考过程」文本直接放进
     * AssistantMessage.content,并在 metadata 里打 {@code {"thinking": true}} 标记;
     * OpenAI 协议(deepseek 等)则把思考内容放在 {@code metadata["reasoningContent"]} 里。
     * 这里统一按这两个约定把「思考」和「正文」分流,避免思考草稿污染最终回答。
     *
     * @param system 系统角色消息(可选):不传用全局默认身份,传了则本次请求临时换一套角色
     * @param tools  要启用的工具(可选):逗号分隔的短名,例如 {@code datetime,weather};
     *                {@code all} = 全开,{@code none} = 一个都不开;
     *                不传 = 用配置的默认工具(app.tools.default-tools)
     */
    @GetMapping(value = "/generateStream", produces = MediaType.TEXT_EVENT_STREAM_VALUE)
    public SseEmitter generateStream(
            @RequestParam(value = "message", defaultValue = "现在是什么模型") String message,
            @RequestParam(value = "chatId", defaultValue = "default") String chatId,
            @RequestParam(value = "system", defaultValue = "") String system,
            @RequestParam(value = "tools", defaultValue = "") String tools) {
        // 整条流的总时限(app.sse-timeout-ms,默认 5 分钟)
        SseEmitter emitter = new SseEmitter(sseProps.getTimeoutMs());

        List<Message> history = loadHistory(chatId);

        // 事件分流(正文 / thinking / error)由 SseChatSupport 统一处理,三条路径行为一致;
        // 回调里只拿到「正文」,思考链不会流进记忆。
        //
        // ⚠️ 这里用 ChatClient 的 spec(不是 ChatModel):要从 .content() 改成 .chatResponse(),
        //    才能拿到 metadata 做 thinking 分流 —— 所以走 pump() 而不是 stream() 便捷方法。
        SseChatSupport.pump(
                newSpec(history, system, message, toolRegistry.resolve(tools))
                        .stream()
                        .chatResponse(),
                emitter,
                // 流正常结束 → 只把正文写回记忆
                answer -> saveToMemory(chatId, message, answer),
                // 一条正文都没有 → 记日志(前端已经收到 error 事件了)
                reason -> log.warn("[stream] 没有正文输出,chatId={} finishReason={} → {}",
                        chatId, reason, ChatContentSupport.emptyAnswerTip(reason)));

        return emitter;
    }

    /**
     * 可用的工具清单 —— {@code ?tools=} 参数的取值范围。
     *
     * <p>前端可以先拉这个清单,把工具做成开关让用户勾选;调试时也可以直接看
     * 「现在到底注册了哪些工具、叫什么名」。
     *
     * <p>工具是<b>按需开启</b>的:不在 {@code ?tools=} 里点名的工具不会发给模型
     * (工具定义本身要占 token,开多了模型还会动不动就调)。
     */
    @GetMapping("/tools")
    public List<ToolRegistry.ToolInfo> tools() {
        return toolRegistry.describe();
    }

    /**
     * 组装本次请求的 ChatClient spec —— 消息的<b>角色</b>在这一步定下来。
     *
     * <p>Spring AI 的 ChatClient 会把 spec 拼成一条 Prompt,顺序固定:
     * <pre>
     *   [system 消息] + [messages(...) 里的历史] + [user 本轮提问]
     * </pre>
     *
     * <p><b>关于 .system(...)</b>:{@code ChatClient.builder(...).defaultSystem(...)} 配的是「全局身份」,
     * 而 {@code .system(text)} 是「本次请求的身份」。Spring AI 2.0 的实现里
     * {@code prompt()} 先拷贝一份默认 spec,{@code system(text)} 直接改写其中的 systemText ——
     * 所以<b>调用一次 .system() 就是整体替换</b>默认身份,不会变成两条 system 消息。
     *
     * <p>本项目把默认身份拆成了「身份」和「输出格式规则」两部分
     * (见 {@link ChatClientConfig#composeSystem}),临时换角色时只换身份、
     * 保留格式规则 —— 格式规则是跟前端渲染器对着写的,丢了页面排版就散架了。
     *
     * @param history 历史对话(记忆里存的只有干净的正文)
     * @param system  本次请求的系统角色(空 → 用全局默认身份)
     * @param message 本轮用户提问
     * @param tools   要启用的工具(空 = 不启用,模型就是普通聊天)
     */
    private ChatClient.ChatClientRequestSpec newSpec(List<Message> history, String system, String message,
                                                     List<Object> tools) {
        ChatClient.ChatClientRequestSpec spec = chatClient.prompt()
                .messages(history) // 历史对话(记忆里存的只有干净的正文)
                .system(ChatClientConfig.composeSystem(system)) // 系统角色:定行为与输出格式
                .user(message);     // 本轮用户消息

        // ⚠️ tools 一个都不开时**不要**调 .tools(...):
        //    虽然传空数组也无害,但少一次无谓的分支,行为也更直白 —— 不传就是「模型看不到任何工具」。
        if (!tools.isEmpty()) {
            spec.tools(tools.toArray());
        }
        return spec;
    }

    /** 读历史对话;chatId 不存在时返回空列表 */
    private List<Message> loadHistory(String chatId) {
        List<Message> history = chatMemory.get(chatId);
        return (history == null) ? List.of() : history;
    }

    /** 写回记忆:只写「本轮提问 + 本轮正文」,思考链永不落盘 */
    private void saveToMemory(String chatId, String userMessage, String assistantAnswer) {
        chatMemory.add(chatId, List.of(
                new UserMessage(userMessage),
                new AssistantMessage(assistantAnswer)));
    }

    // ────────────────────────── 消息操作栏配套接口 ──────────────────────────
    // 前端操作栏:🔊 朗读 / 📋 复制 / ⟳ 重新生成 / 👍 点赞 / 👎 点踩
    // 「重新生成」和「点赞点踩」需要后端配合,契约见前端 Index.vue。
    //
    // ⚠️ 安全:这几个接口目前是裸的,任何人拿到 chatId 就能读别人的会话历史。
    //    生产环境必须加鉴权(至少校验 chatId 的归属)——
    //    chatId 本身是 UUID,只能算"不好猜",不能算访问控制。

    /**
     * 回滚最后一轮记忆 —— 前端「重新生成」按钮的前置动作。
     *
     * <p>前端调用顺序:先 DELETE 这个接口,成功(2xx)后再重新发一次
     * {@code GET /v2/ai/generateStream?message=<同一个提问>&chatId=<同一个 chatId>}。
     * 本接口返回非 2xx 时,前端会弹提示并**放弃重新生成**(不会硬发请求),
     * 避免模型带着上一版答案重答、也避免记忆被写脏。
     *
     * <p>只删最后一轮,前面的上下文留着 —— 重新生成的是「这一轮的回答」,不是清空会话。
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
     * <p>返回的消息顺序与记忆库里存的一致:[u1,a1,u2,a2,…]。
     * 前端按 role 渲染:user 靠右(问),assistant 靠左(答)。
     *
     * <p>turn 是「第几轮」:第 k 轮 = 第 k 条 user + 第 k 条 assistant。
     * assistant 那条带当前轮次(user 那条固定 0)—— 前端用它把「点赞/点踩」
     * 关联到具体某一条回答,{@code turnIndexOf()} 取的就是这个值。
     *
     * <p>每条消息还带一个 {@code messageType}(USER / ASSISTANT / SYSTEM / TOOL),
     * 就是 Spring AI 的 {@code MessageType} 枚举名 —— 角色(role)在前端够用,
     * messageType 是同一件事的「协议视角」,排查问题时对着日志看更直观。
     *
     * @param chatId 对话 ID
     */
    @GetMapping("/chats/{chatId}")
    public List<Map<String, Object>> chatHistory(@PathVariable String chatId) {
        List<Message> messages = memoryOps.findByConversationId(chatId);
        List<Map<String, Object>> out = new ArrayList<>(messages.size());
        int turn = 0;
        for (Message m : messages) {
            // ⚠️ 用 PromptSupport 取 role/text —— 和 /v4/ai/** 同一套实现。
            //    以前这里自己写 instanceof 三元判断,把 TOOL 消息也归成了 "system",
            //    而且强转 ((AbstractMessage) m) 在别的 Message 实现上会 ClassCastException。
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
     * 点赞/点踩上报。
     *
     * <p>前端只上报「点了」,不上报「取消」—— 取消属于前端本地状态。
     * 统计时按「同一 chatId + turnIndex 的最后一条记录为准」处理即可。
     *
     * <p>前端会忽略本接口的失败(try/catch 吞掉),所以这里出错不要抛 5xx,
     * 记日志返回 200 更合适 —— 用户点了赞,不该看到报错。
     */
    @PostMapping("/feedback")
    public Map<String, Object> feedback(@RequestBody Map<String, Object> body) {
        // ⚠️ 别用 String.valueOf(body.getOrDefault("chatId", "")):
        //    body 里如果显式传了 "chatId": null,getOrDefault 返回 null,
        //    String.valueOf(null) 会得到字符串 "null" —— 于是反馈记录里
        //    会出现一个叫 "null" 的会话。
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
