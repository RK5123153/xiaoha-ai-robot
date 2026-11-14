package com.quanxiaoha.xiaohaairobot.config;

import org.springframework.ai.chat.memory.ChatMemoryRepository;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.messages.Message;
import org.springframework.ai.chat.messages.UserMessage;
import org.springframework.stereotype.Component;

import java.util.List;

/**
 * 聊天记忆的「操作层」 —— 在 {@link ChatMemoryRepository} 之上补两个项目自己要的语义。
 *
 * <p><b>为什么不直接在 Controller 里操作 repository</b>:
 * {@link ChatMemoryRepository} 是 Spring AI 的抽象接口,只有 4 个方法
 * (查 ID 列表 / 查历史 / 全量覆盖写 / 清空),
 * 其中<b>没有</b>「回滚最后一轮」这个动作 —— 而前端「重新生成」按钮必须要它。
 * 各存储后端自己实现一遍会造成重复代码,所以统一收口到这里,
 * 换存储后端(Redis/MySQL)时只改这一个类。
 *
 * <p><b>Cassandra 版的存储模型(回滚能成立的原因)</b>:
 * 这套表是「分区键 session_id + 聚簇键 message_timestamp(倒序)」,
 * <b>每一轮对话写一行快照</b>(整段窗口消息打包成一行),
 * 读取时只取最新的一行(LIMIT 1)。所以回滚 = 读出当前窗口 →
 * 砍掉最后一条回复(和它前面那条提问)→ 再写一行新快照,新行时间戳更新,
 * 读取时自然就只看到砍过的内容。
 *
 * <p><b>注意 deleteByConversationId 是「逻辑删除」</b>:
 * Spring AI 的 Cassandra 实现里,清空会话 = 写入一行空消息(不是真的 DELETE 行)。
 * 效果上会话变空(读出来是空的),旧行还留在表里,靠 TTL 到期回收。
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
     * 清空某个会话的全部历史(逻辑删除:写入一行空消息)。
     *
     * @param conversationId 会话 ID
     */
    public void deleteByConversationId(String conversationId) {
        repository.deleteByConversationId(conversationId);
    }

    /**
     * 回滚最后一轮对话(删掉最后一条 assistant 和它前面那条 user)。
     *
     * <p>用途:前端的「重新生成」按钮 —— 重新生成前必须先把上一版问答从记忆里去掉,
     * 否则模型会带着上一版答案重答(变成改写而不是重答),而且每点一次记忆就多脏一轮。
     *
     * <p>删除规则(和旧的文件版实现保持一致):
     * <ul>
     *   <li>最后一条是 assistant → 删它,再删它前面那条 user(正常结构 [u1,a1,u2,a2,…])</li>
     *   <li>最后一条不是 assistant(比如上一轮流被中断,只存了 user)→ 只删它自己。
     *       宁可少删,不能把更早的对话删掉</li>
     *   <li>窗口里只剩一条被中断的 user → 一并删掉。否则「重新生成」重发同一个提问后,
     *       记忆里会同时留着上一轮那条没答完的提问,模型会看到重复的问题</li>
     * </ul>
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
            end = end - 1; // 删 assistant
            if (end > 0 && messages.get(end - 1) instanceof UserMessage) {
                end = end - 1; // 再删它前面的 user
            }
        }
        else {
            end = end - 1; // 最后一条不是 assistant,只删它自己
        }

        // 写回裁剪后的窗口:多写一行的代价是「时间戳更新」,
        // 下次读取取最新一行 → 拿到的就是裁剪后的内容。
        // kept 为空时就是写入一行空消息 = 清空会话(和 deleteByConversationId 一致)。
        List<Message> kept = List.copyOf(messages.subList(0, end));
        repository.saveAll(conversationId, kept);
        return messages.size() - kept.size();
    }
}
