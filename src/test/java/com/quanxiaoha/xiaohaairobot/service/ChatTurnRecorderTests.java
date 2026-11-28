package com.quanxiaoha.xiaohaairobot.service;

import com.quanxiaoha.xiaohaairobot.support.TurnRecord;
import com.quanxiaoha.xiaohaairobot.support.TurnStore;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.mockito.ArgumentMatchers;
import org.springframework.ai.chat.memory.ChatMemory;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.messages.Message;
import org.springframework.ai.chat.messages.UserMessage;

import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;

/**
 * 一轮对话的落库编排(端口 {@code TurnStore} 的两个实现 + 分发器)的单元测试。
 *
 * <p>钉的是三条规则:
 * <ol>
 *   <li>记忆只收成功的轮次(失败轮次没有正文,写进上下文是给模型塞空气);</li>
 *   <li>归档三种结局都收(失败的那轮也要留痕,不然会话列表里会凭空少一轮);</li>
 *   <li>一个目标挂了不影响另一个(Cassandra 抖一下,PostgreSQL 照写)。</li>
 * </ol>
 */
class ChatTurnRecorderTests {

    @Test
    @DisplayName("记忆只收成功的轮次 —— 失败轮次不进上下文")
    void memorySkipsFailedTurns() {
        ChatMemory memory = mock(ChatMemory.class);

        new CassandraMemoryStore(memory).store(turn("问题", "回答", ChatSessionService.STATUS_COMPLETED));
        verify(memory).add(eq("chat-1"), ArgumentMatchers.<List<Message>>any());

        ChatMemory memory2 = mock(ChatMemory.class);
        new CassandraMemoryStore(memory2).store(turn("问题", "", ChatSessionService.STATUS_INTERRUPTED));
        verify(memory2, never()).add(anyString(), ArgumentMatchers.<List<Message>>any());
    }

    @Test
    @DisplayName("记忆里只写正文 —— 不写思考链")
    void memoryStoresOnlyBody() {
        ChatMemory memory = mock(ChatMemory.class);

        new CassandraMemoryStore(memory).store(turn("问题", "回答", ChatSessionService.STATUS_COMPLETED));

        @SuppressWarnings("unchecked")
        ArgumentCaptor<List<Message>> captor = ArgumentCaptor.forClass(List.class);
        verify(memory).add(eq("chat-1"), captor.capture());
        List<Message> saved = captor.getValue();

        assertEquals(2, saved.size());
        assertTrue(saved.get(0) instanceof UserMessage);
        assertTrue(saved.get(1) instanceof AssistantMessage);
        assertEquals("回答", saved.get(1).getText());
    }

    @Test
    @DisplayName("归档三种结局都收")
    void archiveStoresEveryOutcome() {
        ChatSessionService sessions = mock(ChatSessionService.class);
        PostgresArchiveStore store = new PostgresArchiveStore(sessions);

        store.store(turn("问题", "回答", ChatSessionService.STATUS_COMPLETED));
        store.store(turn("问题", "", ChatSessionService.STATUS_INTERRUPTED));
        store.store(turn("问题", "", ChatSessionService.STATUS_ERROR));

        verify(sessions).record(eq("chat-1"), eq("问题"), eq("回答"), any(),
                eq(ChatSessionService.STATUS_COMPLETED), any());
        verify(sessions).record(eq("chat-1"), eq("问题"), eq(""), any(),
                eq(ChatSessionService.STATUS_INTERRUPTED), any());
        verify(sessions).record(eq("chat-1"), eq("问题"), eq(""), any(),
                eq(ChatSessionService.STATUS_ERROR), any());
    }

    @Test
    @DisplayName("一个目标挂了 → 另一个照写,而且不往外抛异常")
    void oneFailingStoreDoesNotStopOthers() {
        TurnStore broken = new TurnStore() {
            @Override
            public void store(TurnRecord turn) {
                throw new RuntimeException("cassandra 挂了");
            }
        };
        List<TurnRecord> received = new ArrayList<>();
        TurnStore healthy = received::add;

        new ChatTurnRecorder(List.of(broken, healthy)).record(turn("问题", "回答", ChatSessionService.STATUS_COMPLETED));

        assertEquals(1, received.size(), "后面的目标照写");
    }

    /** 造一轮对话 */
    private static TurnRecord turn(String question, String answer, String status) {
        return new TurnRecord("chat-1", question, answer, ChatSessionService.TurnMeta.empty(), status);
    }
}
