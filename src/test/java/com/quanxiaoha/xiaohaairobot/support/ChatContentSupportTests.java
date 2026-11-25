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
    @DisplayName("同一个分片里既有思考链又有正文 → 正文不能被丢掉")
    void keepsContentWhenChunkAlsoCarriesReasoning() {
        // OpenAI 协议:reasoning_content 和 content 有可能出现在同一个 delta 里
        AssistantMessage message = AssistantMessage.builder()
                .content("这是正文")
                .properties(Map.of("reasoningContent", "这是思考链"))
                .build();
        ChatResponse response = new ChatResponse(List.of(new Generation(message)));

        ChatContentSupport.StreamChunk chunk = ChatContentSupport.extractChunk(response);

        assertNotNull(chunk, "有内容的分片不该被丢掉");
        assertEquals("这是正文", chunk.text(), "正文优先 —— 思考链是「有则更好」,正文不能丢");
        assertFalse(chunk.thinking(), "这段是正文");
    }

    @Test
    @DisplayName("只有思考链没有正文 → 算思考链(OpenAI 的 reasoningContent)")
    void treatsReasoningOnlyChunkAsThinking() {
        AssistantMessage message = AssistantMessage.builder()
                .content("")
                .properties(Map.of("reasoningContent", "这是思考链"))
                .build();
        ChatResponse response = new ChatResponse(List.of(new Generation(message)));

        ChatContentSupport.StreamChunk chunk = ChatContentSupport.extractChunk(response);

        assertNotNull(chunk);
        assertTrue(chunk.thinking(), "该认成思考链");
        assertEquals("这是思考链", chunk.text());
    }

    @Test
    @DisplayName("Anthropic 的思考链 → 认成思考链,不混进正文")
    void treatsAnthropicThinkingChunkAsThinking() {
        AssistantMessage message = AssistantMessage.builder()
                .content("英文思考过程")
                .properties(Map.of("thinking", true))
                .build();
        ChatResponse response = new ChatResponse(List.of(new Generation(message)));

        ChatContentSupport.StreamChunk chunk = ChatContentSupport.extractChunk(response);

        assertNotNull(chunk);
        assertTrue(chunk.thinking(), "该认成思考链");
        assertEquals("英文思考过程", chunk.text());
    }

    @Test
    @DisplayName("空分片(message_start / ping) → 返回 null,让调用方跳过")
    void skipsEmptyChunk() {
        AssistantMessage message = AssistantMessage.builder().content("").build();
        ChatResponse response = new ChatResponse(List.of(new Generation(message)));

        assertNull(ChatContentSupport.extractChunk(response));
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
}
