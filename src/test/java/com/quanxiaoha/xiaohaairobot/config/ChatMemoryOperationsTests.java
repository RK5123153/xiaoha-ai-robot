package com.quanxiaoha.xiaohaairobot.config;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.ai.chat.memory.ChatMemoryRepository;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.messages.Message;
import org.springframework.ai.chat.messages.UserMessage;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * {@link ChatMemoryOperations} 的单元测试 —— 钉住「记忆窗口视图」的形状。
 *
 * <p>这个视图是运维接口 {@code GET /admin/chats/{chatId}/memory} 的返回体:
 * 它回答的是「模型这一轮实际看到了什么」,所以角色名必须和库里一致(user / assistant),
 * 内容不能是 null(前端直接渲染的)。
 */
class ChatMemoryOperationsTests {

    @Test
    @DisplayName("记忆窗口 → role + content 的可读视图")
    void viewsMemoryWindow() {
        ChatMemoryRepository repository = mock(ChatMemoryRepository.class);
        when(repository.findByConversationId("chat-1")).thenReturn(List.of(
                new UserMessage("我的幸运数字是 7"),
                new AssistantMessage("记住了")));

        List<Map<String, Object>> view = new ChatMemoryOperations(repository).viewByConversationId("chat-1");

        assertEquals(2, view.size());
        assertEquals("user", view.get(0).get("role"));
        assertEquals("我的幸运数字是 7", view.get(0).get("content"));
        assertEquals("assistant", view.get(1).get("role"));
        assertEquals("记住了", view.get(1).get("content"));
    }

    @Test
    @DisplayName("会话不存在 → 空列表(不是 null)")
    void emptyForUnknownConversation() {
        ChatMemoryRepository repository = mock(ChatMemoryRepository.class);
        when(repository.findByConversationId("nope")).thenReturn(List.of());

        List<Map<String, Object>> view = new ChatMemoryOperations(repository).viewByConversationId("nope");

        assertTrue(view.isEmpty());
    }

    @Test
    @DisplayName("原文消息照原样返回(顺序不变)")
    void keepsOriginalOrder() {
        ChatMemoryRepository repository = mock(ChatMemoryRepository.class);
        List<Message> messages = List.of(new UserMessage("u1"), new AssistantMessage("a1"),
                new UserMessage("u2"), new AssistantMessage("a2"));
        when(repository.findByConversationId("chat-1")).thenReturn(messages);

        List<Message> raw = new ChatMemoryOperations(repository).findByConversationId("chat-1");

        assertEquals(messages, raw, "记忆窗口的顺序不能被重排 —— [u1, a1, u2, a2] 就是对话顺序");
    }
}
