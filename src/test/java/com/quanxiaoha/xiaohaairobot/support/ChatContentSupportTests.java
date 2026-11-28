package com.quanxiaoha.xiaohaairobot.support;

import com.quanxiaoha.xiaohaairobot.exception.ModelCallException;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.model.Generation;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * {@link ChatContentSupport#errorTip} 的单元测试 —— 把厂商的原始报错翻成人话。
 *
 * <p>钉的是「前端到底能看到什么」:厂商的 JSON 外壳不能漏到前端,
 * 而我们自己整理过的中文说明要原样透传。
 */
class ChatContentSupportTests {

    @Test
    @DisplayName("厂商的 JSON 报错 → 只留里面 message 那一段")
    void stripsVendorJsonEnvelope() {
        // Anthropic SDK 抛出来的原样消息
        RuntimeException ex = new RuntimeException("400: {\"type\":\"error\",\"error\":{\"type\":\"invalid_request_error\","
                + "\"message\":\"invalid params, unknown model 'deepseek-v3' (2013)\"},\"request_id\":\"0754afa3\"}");

        String tip = ChatContentSupport.errorTip(ex);

        assertTrue(tip.contains("unknown model 'deepseek-v3'"), "厂商说的原因要留着:" + tip);
        assertTrue(!tip.contains("request_id"), "给机器看的字段不该漏到前端:" + tip);
        assertTrue(!tip.contains("\"type\""), "JSON 外壳不该漏到前端:" + tip);
    }

    @Test
    @DisplayName("没有 JSON 外壳 → 去掉状态码前缀")
    void stripsStatusCodePrefix() {
        String tip = ChatContentSupport.errorTip(new RuntimeException("401: Unauthorized"));

        assertEquals("调用模型失败:Unauthorized", tip);
    }

    @Test
    @DisplayName("我们自己包装过的异常 → 整理好的中文原样透传")
    void keepsOurOwnMessage() {
        String message = "调用模型失败:invalid params, unknown model 'x' (2013)。可用模型:MiniMax-M3";

        String tip = ChatContentSupport.errorTip(new ModelCallException(message, new RuntimeException("raw")));

        assertEquals(message, tip);
    }

    @Test
    @DisplayName("异常没有消息 → 至少说清楚是哪种异常")
    void handlesBlankMessage() {
        String tip = ChatContentSupport.errorTip(new RuntimeException());

        assertTrue(tip.startsWith("调用模型失败:"), tip);
        assertTrue(tip.contains("RuntimeException"), tip);
    }

    @Test
    @DisplayName("异常本身是 null → 也要给一句话,不能 NPE")
    void handlesNull() {
        assertEquals("调用模型失败。", ChatContentSupport.errorTip(null));
    }

    @Test
    @DisplayName("非流式响应 → 能取到 reasoning_content(落库用)")
    void extractsReasoningFromNonStreamingResponse() {
        AssistantMessage message = AssistantMessage.builder()
                .content("这是正文")
                .properties(Map.of("reasoningContent", "这是思考链"))
                .build();
        ChatResponse response = new ChatResponse(List.of(new Generation(message)));

        assertEquals("这是思考链", ChatContentSupport.extractReasoning(response));
    }

    @Test
    @DisplayName("非流式响应里没有思考链 → 空串,不是 null")
    void extractsEmptyReasoningWhenAbsent() {
        AssistantMessage message = AssistantMessage.builder().content("只有正文").build();
        ChatResponse response = new ChatResponse(List.of(new Generation(message)));

        assertEquals("", ChatContentSupport.extractReasoning(response));
        assertEquals("", ChatContentSupport.extractReasoning(null));
    }

    @Test
    @DisplayName("非流式的 Anthropic 响应 → 思考链在 anthropicThinkingContents 里,也要能取到")
    void extractsAnthropicReasoningFromNonStreamingResponse() {
        // ⚠️ 实测(Spring AI 2.0.1 + MiniMax):Anthropic 协议的思考链不在 getText() 里,
        //    而是在 metadata["anthropicThinkingContents"] —— 只认 reasoningContent 会整段丢掉。
        AssistantMessage message = AssistantMessage.builder()
                .content("这是正文")
                .properties(Map.of(ChatContentSupport.ANTHROPIC_THINKING_CONTENTS,
                        List.of(new Thinking("我在想"), new Thinking("怎么答"))))
                .build();
        ChatResponse response = new ChatResponse(List.of(new Generation(message)));

        assertEquals("我在想怎么答", ChatContentSupport.extractReasoning(response));
    }

    /** 模拟 Spring AI 内部的思考链记录(生产代码靠同名方法反射取值) */
    record Thinking(String thinking) {
    }

    @Test
    @DisplayName("厂商的内容安全拦截 → 翻成人话,别把内部错误码甩给用户")
    void translatesContentBlockedError() {
        // MiniMax 的真实报错:output = 被拦的是模型的输出
        RuntimeException ex = new RuntimeException("200: {\"type\":\"error\",\"error\":{\"type\":\"api_error\","
                + "\"message\":\"output new_sensitive (1027)\"},\"request_id\":\"abc\"}");

        String tip = ChatContentSupport.errorTip(ex);

        assertTrue(tip.contains("内容安全"), "要说清是内容安全拦截:" + tip);
        assertFalse(tip.contains("new_sensitive"), "厂商内部错误码不该露给用户:" + tip);
        assertFalse(tip.contains("1027"), "厂商内部错误码不该露给用户:" + tip);
        assertFalse(tip.contains("request_id"), "给机器看的字段不该漏到前端:" + tip);
    }

    @Test
    @DisplayName("内容安全拦截 → 认得出是拦提问还是拦回答")
    void detectsContentBlockedSide() {
        RuntimeException onOutput = new RuntimeException(
                "200: {\"type\":\"error\",\"error\":{\"message\":\"output new_sensitive (1027)\"}}");
        RuntimeException onInput = new RuntimeException(
                "200: {\"type\":\"error\",\"error\":{\"message\":\"input new_sensitive (1027)\"}}");

        assertTrue(ChatContentSupport.isContentBlocked(onOutput));
        assertTrue(ChatContentSupport.isContentBlocked(onInput));
        assertTrue(ChatContentSupport.errorTip(onInput).contains("这个问题"),
                "拦提问要提示换个问法:" + ChatContentSupport.errorTip(onInput));
        assertTrue(ChatContentSupport.errorTip(onOutput).contains("回答"),
                "拦回答要提示换个问法:" + ChatContentSupport.errorTip(onOutput));
    }

    @Test
    @DisplayName("普通报错(不是内容拦截) → 不该被误判成内容安全")
    void doesNotMistakeOtherErrorsForContentBlocked() {
        RuntimeException ex = new RuntimeException("400: {\"type\":\"error\",\"error\":{\"type\":\"invalid_request_error\","
                + "\"message\":\"invalid params, unknown model 'x' (2013)\"}}");

        assertFalse(ChatContentSupport.isContentBlocked(ex));
        assertTrue(ChatContentSupport.errorTip(ex).contains("unknown model"),
                "普通报错还是照原样透出厂商原因:" + ChatContentSupport.errorTip(ex));
    }

    @Test
    @DisplayName("finishReason=tool_use → 不是「没有正文」,别建议换个模型")
    void toolUseIsNotAnEmptyAnswer() {
        String tip = ChatContentSupport.emptyAnswerTip("tool_use");

        assertTrue(tip.contains("工具"), "要说清是工具调用:" + tip);
        assertFalse(tip.contains("换一个模型"), "工具调用没闭合跟换模型没关系:" + tip);
    }

    @Test
    @DisplayName("finishReason=pause_turn → 厂商挂起了这一轮,该建议重试而不是换模型")
    void pauseTurnSuggestsRetryNotModelChange() {
        String tip = ChatContentSupport.emptyAnswerTip("pause_turn");

        assertTrue(tip.contains("挂起"), "要说清是厂商挂起的:" + tip);
        assertFalse(tip.contains("换一个模型"), "换个模型照样会被挂起,这是错误建议:" + tip);
        assertTrue(tip.contains("重新问一次"), "要告诉用户重试有用:" + tip);
    }

    @Test
    @DisplayName("重试过几次也要说清楚 —— 用户刷新页面看到的得跟当时屏幕上一样")
    void emptyAnswerTipMentionsAttempts() {
        String once = ChatContentSupport.emptyAnswerTip("pause_turn", 1);
        String twice = ChatContentSupport.emptyAnswerTip("pause_turn", 2);

        assertFalse(once.contains("连续"), "只试了一次就别提「连续」:" + once);
        assertTrue(twice.contains("连续 2 次"), "重试过就要说清楚:" + twice);
    }

    @Test
    @DisplayName("要不要重试:被挂起 / 原因不明 → 重试;已知原因 → 不重试")
    void decidesWhetherToRetry() {
        // 厂商挂起了这一轮 → 原样重发(Anthropic 协议的标准处理)
        assertTrue(ChatContentSupport.shouldRetry("pause_turn", true));
        // 结束原因拿不到 → 不知道是不是被挂起,给一次机会
        assertTrue(ChatContentSupport.shouldRetry(null, true));
        assertTrue(ChatContentSupport.shouldRetry("", true));
        // 原因已知而且不是被挂起 → 重发只会再撞一次同样的墙
        assertFalse(ChatContentSupport.shouldRetry("max_tokens", true));
        assertFalse(ChatContentSupport.shouldRetry("tool_use", true));
        // 已经吐过正文 → 重发会把那半截重复一遍
        assertFalse(ChatContentSupport.shouldRetry("pause_turn", false));
    }
}
