package com.quanxiaoha.xiaohaairobot.utils;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * {@link StringUtil} 的单元测试 —— 不起 Spring 上下文。
 *
 * <p>摘要截取的规则被「新建对话」和「归档时补建会话头」共用,这里把它钉死:
 * 空输入返回空串、超长截断加省略号、首尾空白要去掉。
 */
class StringUtilTests {

    @Test
    @DisplayName("短文本 → 原样返回(去掉首尾空白)")
    void shortText() {
        assertEquals("你好", StringUtil.truncate("你好", 20));
        assertEquals("你好", StringUtil.truncate("  你好  ", 20));
    }

    @Test
    @DisplayName("超长文本 → 截断到 maxLength 并补省略号(总长度不超过上限)")
    void longText() {
        String text = "一".repeat(50);
        String summary = StringUtil.truncate(text, 20);
        assertEquals(20, summary.length(), "结果长度不能超过 maxLength(要留给省略号一个位置)");
        assertTrue(summary.endsWith(StringUtil.ELLIPSIS));
        assertTrue(summary.startsWith("一".repeat(19)));
    }

    @Test
    @DisplayName("空输入 → 空串(不是 null)")
    void blankInput() {
        assertEquals("", StringUtil.truncate(null, 20));
        assertEquals("", StringUtil.truncate("", 20));
        assertEquals("", StringUtil.truncate("   ", 20));
        // 全角空格也是空白
        assertEquals("", StringUtil.truncate("　　", 20));
    }

    @Test
    @DisplayName("maxLength 小于等于 0 → 空串")
    void nonPositiveMaxLength() {
        assertEquals("", StringUtil.truncate("你好", 0));
        assertEquals("", StringUtil.truncate("你好", -1));
    }

    @Test
    @DisplayName("全角空格不算首尾空白里的 ASCII 空白 —— strip 能去掉它")
    void fullWidthSpace() {
        assertEquals("你好", StringUtil.truncate("　你好　", 20));
    }
}
