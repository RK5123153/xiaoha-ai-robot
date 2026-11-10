package com.quanxiaoha.xiaohaairobot.config;

import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.messages.Message;
import org.springframework.ai.chat.messages.UserMessage;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * <b>手写版</b>聊天记忆仓库 —— <b>不依赖</b> Spring AI 的 {@code ChatMemory} 抽象。
 *
 * <p>教程里的原始实现就一句话:
 * <pre>
 *   // 存储聊天对话
 *   private Map&lt;String, List&lt;Message&gt;&gt; chatMemoryStore = new ConcurrentHashMap&lt;&gt;();
 * </pre>
 * 键是「对话的唯一标识」(chatId),值是这个会话的消息列表(用户角色消息 + 助手角色消息交替)。
 * 每次请求把整份列表拼进 Prompt 发给模型,模型就有了「记忆」。
 *
 * <p>本类保留这个结构,但把教程版在生产环境会踩的 5 个坑都补上了(每一处代码都标了原因):
 *
 * <table border="1">
 *   <caption>教程版 vs 本实现</caption>
 *   <tr><th>坑</th><th>教程版</th><th>本实现</th></tr>
 *   <tr><td>并发写</td>
 *       <td>多个请求共享同一个 {@code ArrayList},并发 add 会丢数据/抛
 *           {@code ConcurrentModificationException}</td>
 *       <td>所有读写都在同一把锁里,一个 chatId 一轮对话是一个原子操作</td></tr>
 *   <tr><td>会话无限增长</td>
 *       <td>chatId 由客户端传,恶意传随机值就能把内存吃光(OOM)</td>
 *       <td>LRU 淘汰,最多保留 {@code app.manual-memory.max-conversations} 个会话</td></tr>
 *   <tr><td>单会话无限增长</td>
 *       <td>消息只增不减,聊得越久,每次请求塞给模型的 token 越多,迟早超上下文</td>
 *       <td>滑动窗口,只保留最近 {@code app.manual-memory.max-messages} 条</td></tr>
 *   <tr><td>失败留半截对话</td>
 *       <td>先把 user 消息塞进 map 再调模型,模型报错 → 历史里留下一条没人答的提问</td>
 *       <td>调通之后才写回「用户提问 + 助手回复」这一整轮</td></tr>
 *   <tr><td>重启即丢</td>
 *       <td>纯内存,进程退出全没了</td>
 *       <td>本类同样只放内存(<b>这是手写版的固有代价</b>);
 *           要落盘请用 {@link FileChatMemoryRepository}(/v2/ai/** 走的就是它)</td></tr>
 * </table>
 *
 * <p>另外比教程版多带一个 {@code updatedAt}:会话的最后活跃时间,
 * 用来在接口里排序、看「谁在活跃」,以及做 LRU 淘汰的辅助判断。
 */
@Component
public class ManualChatMemoryStore {

    /**
     * 聊天记录仓库 —— 键 = 对话唯一标识(chatId),值 = 该会话的消息列表。
     *
     * <p>用 {@code LinkedHashMap}(accessOrder = true)实现 LRU:
     * 超过 {@code maxConversations} 个会话时,自动淘汰最久没访问的那个。
     * 教程版的 {@code ConcurrentHashMap} 没有这个能力 —— 会话数只增不减。
     */
    private final Map<String, Conversation> chatMemoryStore;

    /** 单个会话最多保留多少条消息(滑动窗口) */
    private final int maxMessages;

    public ManualChatMemoryStore(
            @Value("${app.manual-memory.max-conversations:200}") int maxConversations,
            @Value("${app.manual-memory.max-messages:50}") int maxMessages) {
        this.maxMessages = maxMessages;
        this.chatMemoryStore = Collections.synchronizedMap(
                new LinkedHashMap<>(16, 0.75f, true) {
                    @Override
                    protected boolean removeEldestEntry(Map.Entry<String, Conversation> eldest) {
                        return size() > maxConversations;
                    }
                });
    }

    /**
     * 一个会话:消息列表 + 最后活跃时间。
     *
     * <p>教程版直接用 {@code List<Message>} 当 value;这里包一层是为了挂一个时间戳。
     */
    public static final class Conversation {
        private final List<Message> messages = new ArrayList<>();
        private long updatedAt = System.currentTimeMillis();

        List<Message> messages() {
            return messages;
        }

        long updatedAt() {
            return updatedAt;
        }

        void touch() {
            this.updatedAt = System.currentTimeMillis();
        }
    }

    /**
     * 读某个会话的历史消息(不含本轮提问)。
     *
     * <p>返回的是<b>副本</b>:调用方拿到的列表随便改都不会污染仓库,
     * 也不会和别的线程正在写的列表打架(教程版把内部 list 直接暴露出去,是并发 bug 的源头)。
     *
     * @param chatId 对话唯一标识
     * @return 历史消息(没有这个会话时返回空列表)
     */
    public List<Message> history(String chatId) {
        synchronized (chatMemoryStore) {
            Conversation conversation = chatMemoryStore.get(chatId);
            if (conversation == null) {
                return List.of();
            }
            return List.copyOf(conversation.messages());
        }
    }

    /**
     * 追加一整轮对话(用户提问 + 助手回复)。
     *
     * <p><b>为什么两件事一起做</b>:教程版是「先 add 用户消息 → 调模型 → 再 add 助手消息」,
     * 万一中间模型报错/超时,历史里就留下了一条没人回答的提问,
     * 下一轮模型看到「上一条是用户问了个问题,但没有回答」,容易自己脑补一个答案继续往下聊。
     * 这里改成「调通了才写回」,一轮要么完整落库、要么完全不落。
     *
     * <p>助手消息只写<b>正文</b>:开着深度思考的模型,响应里既有「思考」也有「正文」,
     * 把思考草稿当成助手消息存进去,下一轮模型就会跟着英文推理流说话(项目里踩过这个坑)。
     *
     * @param chatId          对话唯一标识
     * @param userMessage     用户本轮提问
     * @param assistantAnswer 助手本轮回复(纯正文)
     */
    public void appendTurn(String chatId, String userMessage, String assistantAnswer) {
        synchronized (chatMemoryStore) {
            Conversation conversation = chatMemoryStore.computeIfAbsent(chatId, k -> new Conversation());
            conversation.messages().add(new UserMessage(userMessage));
            conversation.messages().add(new AssistantMessage(assistantAnswer));
            conversation.touch();
            trim(conversation.messages());
        }
    }

    /** 滑动窗口:只保留最近 maxMessages 条,超出的从最老的地方丢 */
    private void trim(List<Message> messages) {
        while (messages.size() > maxMessages) {
            messages.remove(0);
        }
    }

    /**
     * 清空某个会话(释放内存)。
     *
     * @return true = 这个会话本来存在,已经被清掉;false = 本来就没有
     */
    public boolean clear(String chatId) {
        synchronized (chatMemoryStore) {
            return chatMemoryStore.remove(chatId) != null;
        }
    }

    /**
     * 全部会话的概览 —— 教程里让人「Debug 一下字典,看看聊天历史有没有记下来」,
     * 这里直接做成接口。
     *
     * @return chatId → 消息条数 / 轮数 / 最后活跃时间
     */
    public List<Snapshot> snapshots() {
        List<Snapshot> out = new ArrayList<>();
        synchronized (chatMemoryStore) {
            for (Map.Entry<String, Conversation> entry : chatMemoryStore.entrySet()) {
                List<Message> messages = entry.getValue().messages();
                int userCount = 0;
                for (Message m : messages) {
                    if (m instanceof UserMessage) {
                        userCount++;
                    }
                }
                out.add(new Snapshot(entry.getKey(), messages.size(), userCount, entry.getValue().updatedAt()));
            }
        }
        return out;
    }

    /** 当前会话总数 */
    public int conversationCount() {
        synchronized (chatMemoryStore) {
            return chatMemoryStore.size();
        }
    }

    /**
     * 一个会话的概览。
     *
     * @param chatId       对话唯一标识
     * @param messageCount 消息总条数(user + assistant)
     * @param turnCount    对话轮数(用户提问的条数)
     * @param updatedAt    最后活跃时间(毫秒时间戳)
     */
    public record Snapshot(String chatId, int messageCount, int turnCount, long updatedAt) {
    }
}
