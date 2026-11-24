package com.quanxiaoha.xiaohaairobot.support;

import com.quanxiaoha.xiaohaairobot.config.SseProperties;
import com.quanxiaoha.xiaohaairobot.config.ToolProperties;
import com.quanxiaoha.xiaohaairobot.service.ChatSessionService;
import com.quanxiaoha.xiaohaairobot.service.ChatSessionService.TurnMeta;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentMatchers;
import org.springframework.ai.chat.client.ChatClient;
import org.springframework.ai.chat.memory.ChatMemory;
import org.springframework.ai.chat.messages.Message;

import java.util.List;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;

/**
 * {@link ChatSupport} 的单元测试 —— 钉住「记忆写失败不许连累归档」。
 *
 * <p>Cassandra(记忆)和 PostgreSQL(完整留档)是两套存储:前者只是给模型当上下文的近场窗口,
 * 后者是给人看的全量历史。Cassandra 抖一下就把整轮对话从历史里抹掉,太亏了。
 */
class ChatSupportTests {

    @Test
    @DisplayName("记忆写回失败 → 归档照写,而且不往外抛异常")
    void archivesEvenWhenMemoryWriteFails() {
        ChatMemory memory = mock(ChatMemory.class);
        // ⚠️ ChatMemory 有两个 add 重载(String,Message) 和 (String,List<Message>)——
        //    不写死泛型的话 any() 会被判成「引用不明确」
        doThrow(new RuntimeException("cassandra 挂了"))
                .when(memory).add(anyString(), ArgumentMatchers.<List<Message>>any());
        ChatSessionService sessions = mock(ChatSessionService.class);

        ChatSupport support = support(memory, sessions);

        // 不抛异常:这个方法跑在 SSE 回调里,抛出去会被 reactor 当成「流失败」——
        // 前端明明已经收到完整回答了,却又收到一个 error 事件
        support.remember("chat-1", "问题", "回答", TurnMeta.empty());

        verify(sessions).record(eq("chat-1"), eq("问题"), eq("回答"),
                any(), eq(ChatSessionService.STATUS_COMPLETED));
    }

    @Test
    @DisplayName("记忆写回成功 → 记忆和归档都写")
    void writesMemoryAndArchive() {
        ChatMemory memory = mock(ChatMemory.class);
        ChatSessionService sessions = mock(ChatSessionService.class);

        ChatSupport support = support(memory, sessions);
        support.remember("chat-1", "问题", "回答", TurnMeta.empty());

        verify(memory).add(eq("chat-1"), ArgumentMatchers.<List<Message>>any());
        verify(sessions).record(eq("chat-1"), eq("问题"), eq("回答"),
                any(), eq(ChatSessionService.STATUS_COMPLETED));
    }

    /** 组一个只用到「记忆 + 归档」的 ChatSupport(其余依赖这轮用不到) */
    private static ChatSupport support(ChatMemory memory, ChatSessionService sessions) {
        return new ChatSupport(mock(ChatClient.class), memory, new SseProperties(),
                new ToolProperties(), sessions, null);
    }
}
