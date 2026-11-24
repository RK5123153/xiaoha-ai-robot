package com.quanxiaoha.xiaohaairobot.support;

import com.quanxiaoha.xiaohaairobot.exception.ModelCallException;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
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
}
