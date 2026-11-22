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
 * 手写版聊天记忆仓库 —— 不依赖 Spring AI 的 {@code ChatMemory} 抽象,纯内存存储。
 *
 * <p>内置加固:读写同一把锁(防并发写)、LRU 淘汰会话数、滑动窗口限条数、调通才写回整轮(不留半截对话)。
 */
@Component
public class ManualChatMemoryStore {

    /**
     * 聊天记录仓库 —— 键 = 对话唯一标识(chatId),值 = 该会话的消息列表。
     *
     * <p>{@code LinkedHashMap}(accessOrder = true)实现 LRU:超过 {@code maxConversations} 个会话时淘汰最久未访问的。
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
     * 一个会话:消息列表 + 最后活跃时间(比直接用 {@code List<Message>} 多挂一个时间戳)。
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
     * <p>返回副本:调用方随便改都不会污染仓库,也不会和别的线程正在写的列表打架。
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
     * 追加一整轮对话(用户提问 + 助手回复),调通才写回 —— 一轮要么完整落库、要么完全不落。
     *
     * <p>助手消息只写正文:把思考草稿存进去,下一轮模型就会跟着英文推理流说话。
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
     * 全部会话的概览。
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
