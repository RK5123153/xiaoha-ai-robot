package com.quanxiaoha.xiaohaairobot.support;

import com.quanxiaoha.xiaohaairobot.config.ToolProperties;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.ai.chat.client.ChatClient;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.messages.Message;
import org.springframework.ai.chat.messages.MessageType;
import org.springframework.ai.chat.messages.UserMessage;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.model.Generation;
import org.springframework.ai.chat.prompt.ChatOptions;
import org.springframework.ai.chat.prompt.Prompt;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * {@link ChatPromptFactory} 的单元测试 —— 钉住「发给模型的请求长什么样」。
 *
 * <p>这是两条对话路径(/v2/ai/** 和 /chat/completion)共用的组装逻辑:
 * 组装错了(比如历史跑到系统提示词前面、或者本轮提问被历史盖住),两边一起错。
 */
class ChatPromptFactoryTests {

    @Test
    @DisplayName("组装出来的顺序固定:[系统提示词] + [历史] + [本轮提问]")
    void assemblesSystemHistoryUser() {
        ChatModel model = mockModel();
        ChatPromptFactory factory = new ChatPromptFactory(new ToolProperties());
        List<Message> history = List.of(new UserMessage("上一轮问的"), new AssistantMessage("上一轮答的"));

        factory.build(ChatClient.builder(model).build(), null, history, null, "这一轮问的", List.of())
                .call().chatResponse();

        ArgumentCaptor<Prompt> captor = ArgumentCaptor.forClass(Prompt.class);
        verify(model).call(captor.capture());
        List<Message> sent = captor.getValue().getInstructions();

        assertEquals(4, sent.size(), "系统提示词 + 2 条历史 + 本轮提问 = 4 条");
        assertEquals(MessageType.SYSTEM, sent.get(0).getMessageType(), "系统提示词必须在最前");
        assertEquals("上一轮问的", sent.get(1).getText(), "历史按原顺序");
        assertEquals("上一轮答的", sent.get(2).getText());
        assertEquals("这一轮问的", sent.get(3).getText(), "本轮提问在最后");
    }

    @Test
    @DisplayName("历史为空时,请求里只有 [系统提示词] + [本轮提问]")
    void withoutHistory() {
        ChatModel model = mockModel();
        ChatPromptFactory factory = new ChatPromptFactory(new ToolProperties());

        factory.build(ChatClient.builder(model).build(), null, List.of(), null, "这一轮问的", List.of())
                .call().chatResponse();

        ArgumentCaptor<Prompt> captor = ArgumentCaptor.forClass(Prompt.class);
        verify(model).call(captor.capture());
        List<Message> sent = captor.getValue().getInstructions();

        assertEquals(2, sent.size());
        assertEquals(MessageType.SYSTEM, sent.get(0).getMessageType());
        assertEquals("这一轮问的", sent.get(1).getText());
    }

    @Test
    @DisplayName("自定义系统角色 → 换身份,但保留格式规则")
    void composesCustomRole() {
        ChatModel model = mockModel();
        ChatPromptFactory factory = new ChatPromptFactory(new ToolProperties());

        factory.build(ChatClient.builder(model).build(), null, List.of(), "你是猫娘", "喵", List.of())
                .call().chatResponse();

        ArgumentCaptor<Prompt> captor = ArgumentCaptor.forClass(Prompt.class);
        verify(model).call(captor.capture());
        String system = captor.getValue().getInstructions().get(0).getText();

        assertTrue(system.contains("你是猫娘"), system);
        assertTrue(system.contains("Markdown"), "格式规则要保留 —— 前端渲染器依赖它:" + system);
    }

    /** 一个只会回固定答案的模型(顺便断言「请求确实发出去了」) */
    private static ChatModel mockModel() {
        ChatModel model = mock(ChatModel.class);
        // ⚠️ ChatModel.getOptions() 是 default 方法,mock 不会真的去调它 → 必须显式给值,
        //    不然 ChatClient 内部 mutate() 会 NPE
        when(model.getOptions()).thenReturn(ChatOptions.builder().build());
        when(model.call(any(Prompt.class))).thenReturn(new ChatResponse(
                List.of(new Generation(new AssistantMessage("回答")))));
        return model;
    }
}
