package com.quanxiaoha.xiaohaairobot.support;

import com.quanxiaoha.xiaohaairobot.model.vo.customer.RagHitVO;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * {@link StreamPayload} 的单元测试 —— SSE 分片的 JSON 信封。
 *
 * <p>⚠️ <b>为什么这些也要测</b>:data 是手拼的 JSON 字符串,
 * 拼错一个引号前端就 {@code JSON.parse} 失败 —— 整个回答直接废掉。
 * 而且<b>错得很安静</b>:后端不报错,前端只是「收不到内容」。
 */
class StreamPayloadTests {

    @Test
    @DisplayName("正文信封:引号 / 换行 / 反斜杠都要转义")
    void envelopeEscapesSpecialChars() {
        String json = StreamPayload.envelope("他说\"你好\"\n第二行\\结束");
        assertTrue(json.startsWith("{\"v\":\""), "信封格式: " + json);
        assertTrue(json.contains("\\\""), "引号要转义: " + json);
        assertTrue(json.contains("\\n"), "换行要转义: " + json);
        assertTrue(json.contains("\\\\"), "反斜杠要转义: " + json);
    }

    @Test
    @DisplayName("知识来源 → JSON 数组(文件名 + 小节 + 距离)")
    void knowledgeIsJsonArray() {
        String json = StreamPayload.knowledge(List.of(
                RagHitVO.builder()
                        .originalFileName("常见问题.md")
                        .heading("常见问题 > 退款政策")
                        .distance(0.13D)
                        .build()));

        assertTrue(json.startsWith("[{"), "是数组: " + json);
        assertTrue(json.contains("\"file\":\"常见问题.md\""), "文件名: " + json);
        assertTrue(json.contains("\"heading\":\"常见问题 > 退款政策\""), "小节: " + json);
        assertTrue(json.contains("\"distance\":0.13"), "距离: " + json);
    }

    @Test
    @DisplayName("关键词召回的命中没有距离 → distance 写成 null(不是 0.0)")
    void knowledgeWithoutDistance() {
        String json = StreamPayload.knowledge(List.of(
                RagHitVO.builder().originalFileName("常见问题.md").build()));

        assertTrue(json.contains("\"distance\":null"), "没有距离就是 null: " + json);
    }

    @Test
    @DisplayName("没有命中 → 空数组(前端不用特判 null)")
    void knowledgeEmpty() {
        assertEquals("[]", StreamPayload.knowledge(List.of()));
        assertEquals("[]", StreamPayload.knowledge(null));
    }
}
