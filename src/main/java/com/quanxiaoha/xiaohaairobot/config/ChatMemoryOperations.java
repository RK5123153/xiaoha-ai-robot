package com.quanxiaoha.xiaohaairobot.config;

import org.springframework.ai.chat.memory.ChatMemoryRepository;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.messages.Message;
import org.springframework.ai.chat.messages.UserMessage;
import org.springframework.stereotype.Component;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 聊天记忆的「操作层」 —— 在 {@link ChatMemoryRepository} 之上补「回滚最后一轮」这个动作。
 *
 * <p>Cassandra 版每轮对话写一行窗口快照(读取时只取最新一行),回滚 = 读出窗口 → 砍掉最后两条 → 再写一行。
 * ⚠️ {@code deleteByConversationId} 是逻辑删除:写入一行空消息,旧行靠 TTL 回收。
 */
@Component
public class ChatMemoryOperations {

    private final ChatMemoryRepository repository;

    public ChatMemoryOperations(ChatMemoryRepository repository) {
        this.repository = repository;
    }

    /** 所有会话 ID(运维接口用) */
    public List<String> findConversationIds() {
        return repository.findConversationIds();
    }

    /**
     * 读某个会话的历史消息,顺序是 [u1, a1, u2, a2, …]。
     *
     * @param conversationId 会话 ID
     * @return 历史消息(会话不存在时返回空列表)
     */
    public List<Message> findByConversationId(String conversationId) {
        return repository.findByConversationId(conversationId);
    }

    /**
     * 读某个会话的记忆窗口,并转成「人能看懂」的形状(role + content)。
     *
     * <p>这是<b>模型这一轮实际看到的上下文</b>(滑动窗口里最近的那些消息)——
     * 和 {@code GET /v2/ai/chats/{uuid}} 返回的 PostgreSQL 完整归档不是一回事:
     * 归档是全量历史,记忆窗口只留最近 N 条。
     *
     * @param conversationId 会话 ID
     * @return 窗口里的消息(会话不存在时返回空列表)
     */
    public List<Map<String, Object>> viewByConversationId(String conversationId) {
        return repository.findByConversationId(conversationId).stream()
                .map(message -> {
                    Map<String, Object> item = new LinkedHashMap<>();
                    item.put("role", message.getMessageType().name().toLowerCase());
                    item.put("content", message.getText() == null ? "" : message.getText());
                    return item;
                })
                .toList();
    }

    /**
     * 清空某个会话的全部历史(逻辑删除:写入一行空消息)。
     *
     * @param conversationId 会话 ID
     */
    public void deleteByConversationId(String conversationId) {
        repository.deleteByConversationId(conversationId);
    }

    /**
     * 回滚最后一轮对话(删掉最后一条 assistant 和它前面那条 user)—— 前端「重新生成」按钮用。
     *
     * <p>最后一条不是 assistant(比如上一轮流被中断)→ 只删它自己;窗口里只剩一条被中断的 user → 一并删掉,
     * 否则「重新生成」重发同一个提问后模型会看到重复的问题。
     *
     * @param conversationId 会话 ID
     * @return 被删掉的消息条数(0 = 本来就没有可删的)
     */
    public int deleteLastTurn(String conversationId) {
        List<Message> messages = repository.findByConversationId(conversationId);
        if (messages.isEmpty()) {
            return 0;
        }

        // 从尾部往前找:最后一条 assistant,以及它前面那条 user
        int end = messages.size();
        if (messages.get(end - 1) instanceof AssistantMessage) {
            end = end - 1;
            if (end > 0 && messages.get(end - 1) instanceof UserMessage) {
                end = end - 1;
            }
        }
        else {
            end = end - 1;
        }

        // 写回裁剪后的窗口:多写一行 → 时间戳更新,下次读取取最新一行就是裁剪后的内容。
        // kept 为空时等于写入一行空消息 = 清空会话。
        List<Message> kept = List.copyOf(messages.subList(0, end));
        repository.saveAll(conversationId, kept);
        return messages.size() - kept.size();
    }
}
