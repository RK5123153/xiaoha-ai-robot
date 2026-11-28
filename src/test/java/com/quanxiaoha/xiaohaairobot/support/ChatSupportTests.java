package com.quanxiaoha.xiaohaairobot.support;

import com.quanxiaoha.xiaohaairobot.config.ChatRetryProperties;
import com.quanxiaoha.xiaohaairobot.config.SseProperties;
import com.quanxiaoha.xiaohaairobot.config.ToolProperties;
import com.quanxiaoha.xiaohaairobot.service.CassandraMemoryStore;
import com.quanxiaoha.xiaohaairobot.service.ChatSessionService;
import com.quanxiaoha.xiaohaairobot.service.ChatSessionService.TurnMeta;
import com.quanxiaoha.xiaohaairobot.service.ChatTurnRecorder;
import com.quanxiaoha.xiaohaairobot.service.PostgresArchiveStore;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentMatchers;
import org.springframework.ai.chat.client.ChatClient;
import org.springframework.ai.chat.memory.ChatMemory;
import org.springframework.ai.chat.messages.Message;
import org.springframework.ai.chat.messages.UserMessage;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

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
                any(), eq(ChatSessionService.STATUS_COMPLETED), any());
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
                any(), eq(ChatSessionService.STATUS_COMPLETED), any());
    }

    @Test
    @DisplayName("思考链 → 进归档(刷新页面还能回看),但不进记忆")
    void archivesReasoningButKeepsItOutOfMemory() {
        ChatMemory memory = mock(ChatMemory.class);
        ChatSessionService sessions = mock(ChatSessionService.class);

        ChatSupport support = support(memory, sessions);
        support.remember("chat-1", "问题", "回答", TurnMeta.empty(), "我在想该答什么");

        // 归档里带着思考链
        verify(sessions).record(eq("chat-1"), eq("问题"), eq("回答"),
                any(), eq(ChatSessionService.STATUS_COMPLETED), eq("我在想该答什么"));
        // ⚠️ 但记忆里只有正文:思考链进了上下文,模型后面几轮就会跟着英文推理流说话
        verify(memory).add(eq("chat-1"), ArgumentMatchers.<List<Message>>argThat(messages -> messages.size() == 2
                && messages.get(1).getText().equals("回答")));
    }

    @Test
    @DisplayName("按 chatId 取历史 —— 不同 chatId 各取各的(互不串味)")
    void readsHistoryPerChatId() {
        ChatMemory memory = mock(ChatMemory.class);
        when(memory.get("chat-a")).thenReturn(List.of(new UserMessage("A 的历史")));
        when(memory.get("chat-b")).thenReturn(List.of());

        ChatSupport support = support(memory, mock(ChatSessionService.class));

        assertEquals(1, support.history("chat-a").size(), "chat-a 该拿到自己的历史");
        assertTrue(support.history("chat-b").isEmpty(), "chat-b 不该看到 chat-a 的历史");
        verify(memory).get("chat-a");
        verify(memory).get("chat-b");
    }

    @Test
    @DisplayName("仓库返回 null → 空列表,不能把 null 抛给调用方")
    void historyNeverReturnsNull() {
        ChatMemory memory = mock(ChatMemory.class);
        when(memory.get(anyString())).thenReturn(null);

        ChatSupport support = support(memory, mock(ChatSessionService.class));

        assertTrue(support.history("chat-x").isEmpty());
    }

    @Test
    @DisplayName("调用出错 → 失败原因要存进归档,不然刷新页面只剩一个空气泡")
    void archivesFailureReason() {
        ChatMemory memory = mock(ChatMemory.class);
        ChatSessionService sessions = mock(ChatSessionService.class);

        ChatSupport support = support(memory, sessions);

        support.turnHandler("chat-1", "问题", () -> TurnMeta.empty(), "[test] ")
                .onError(new RuntimeException("boom"));

        // ⚠️ 存进去的是「能给用户看的那句话」,不是空串 —— 用户刷新页面要知道刚才发生了什么
        verify(sessions).record(eq("chat-1"), eq("问题"), eq("调用模型失败:boom"),
                any(), eq(ChatSessionService.STATUS_ERROR), any());
        // ⚠️ 但这段话不能进模型的上下文:失败轮次压根不写记忆
        verify(memory, never()).add(anyString(), ArgumentMatchers.<List<Message>>any());
    }

    @Test
    @DisplayName("调用出错 → 归档里的失败原因也要翻译成人话")
    void archivesFriendlyFailureReason() {
        ChatMemory memory = mock(ChatMemory.class);
        ChatSessionService sessions = mock(ChatSessionService.class);

        ChatSupport support = support(memory, sessions);

        RuntimeException vendorError = new RuntimeException("200: {\"type\":\"error\",\"error\":{\"type\":\"api_error\","
                + "\"message\":\"output new_sensitive (1027)\"}}");
        support.turnHandler("chat-1", "问题", () -> TurnMeta.empty(), "[test] ")
                .onError(vendorError);

        verify(sessions).record(eq("chat-1"), eq("问题"),
                eq("⚠️ 这次回答被模型服务商的内容安全策略拦截了(模型生成的内容涉及服务商限制的话题)。"
                        + "换个问法试试,或者关掉「联网搜索」再问一次 —— 搜回来的内容最容易触发拦截。"),
                any(), eq(ChatSessionService.STATUS_ERROR), any());
    }

    @Test
    @DisplayName("token 数 → 后面那帧没带 usage 时,不能把已经记下的抹掉")
    void keepsTokenCountWhenLaterChunkHasNoUsage() {
        TurnMeta withTokens = new TurnMeta("MiniMax-M3", 117);
        TurnMeta withoutTokens = new TurnMeta("MiniMax-M3", null);

        // 中间帧没 usage → 保住之前记下的 token 数
        assertEquals(117, ChatSupport.keepUsage(withTokens, withoutTokens).totalTokens());
        // 新的这一帧带了 usage → 用新的
        assertEquals(200, ChatSupport.keepUsage(withTokens, new TurnMeta("MiniMax-M3", 200)).totalTokens());
        // 还没有 → 直接收下第一份
        assertEquals(117, ChatSupport.keepUsage(null, withTokens).totalTokens());
        // null 安全
        assertEquals(117, ChatSupport.keepUsage(withTokens, null).totalTokens());
    }

    /** 组一个只用到「记忆 + 归档」的 ChatSupport(其余依赖这轮用不到) */
    private static ChatSupport support(ChatMemory memory, ChatSessionService sessions) {
        // 落库走端口:记忆(Cassandra)+ 归档(PostgreSQL)两个目标,由 ChatTurnRecorder 分发
        ChatTurnRecorder recorder = new ChatTurnRecorder(List.of(
                new CassandraMemoryStore(memory),
                new PostgresArchiveStore(sessions)));
        return new ChatSupport(mock(ChatClient.class), memory, new SseProperties(),
                new ChatPromptFactory(new ToolProperties()), recorder, null, new ChatRetryProperties());
    }
}
