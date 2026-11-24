package com.quanxiaoha.xiaohaairobot.service;

import com.quanxiaoha.xiaohaairobot.support.TurnRecord;
import com.quanxiaoha.xiaohaairobot.support.TurnStore;
import org.springframework.ai.chat.memory.ChatMemory;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.messages.UserMessage;
import org.springframework.core.annotation.Order;
import org.springframework.stereotype.Component;

import java.util.List;

/**
 * 记忆落库目标 —— 把这一轮写进 Cassandra 的滑动窗口(模型下一轮的上下文)。
 *
 * <p><b>只收成功的轮次</b>:失败轮次没有正文,写进上下文等于给模型塞一条空回答。
 *
 * <p>⚠️ 只写正文,不写思考链:思考链进了上下文,模型后面几轮就会跟着英文推理流说话。
 */
@Component
@Order(1)
public class CassandraMemoryStore implements TurnStore {

    /** 聊天记忆(滑动窗口,后端是 Cassandra) */
    private final ChatMemory chatMemory;

    public CassandraMemoryStore(ChatMemory chatMemory) {
        this.chatMemory = chatMemory;
    }

    @Override
    public void store(TurnRecord turn) {
        if (!turn.completed()) {
            return;
        }
        chatMemory.add(turn.chatId(), List.of(
                new UserMessage(turn.userMessage()),
                new AssistantMessage(turn.assistantAnswer())));
    }
}
