package com.quanxiaoha.xiaohaairobot.support;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * {@link PreciseTermSupport} 的单元测试 —— 挑「精确词」的规则。
 *
 * <p>挑错的两种后果都不轻:
 * <ul>
 *   <li><b>漏挑</b>:「A3052 支持蓝牙吗」里的型号没被挑出来 → 关键词召回这条路直接失效,
 *       精确查询又退回纯向量(而向量在这类查询上不可靠);</li>
 *   <li><b>乱挑</b>:把「89 元」「15 优惠券」这种普通数字也当成精确词 →
 *       满世界去字面匹配,召回一堆不相干的块。</li>
 * </ul>
 */
class PreciseTermSupportTests {

    @Test
    @DisplayName("型号 / 错误码 → 挑出来")
    void picksModelAndErrorCode() {
        assertEquals(List.of("A3052"), PreciseTermSupport.extract("A3052 支持蓝牙吗"));
        assertEquals(List.of("ERR_0x8007"), PreciseTermSupport.extract("报错 ERR_0x8007 怎么处理"));
        assertEquals(List.of("X100"), PreciseTermSupport.extract("X100 这个型号怎么升级固件"));
    }

    @Test
    @DisplayName("纯数字 / 纯字母 → 不挑(那是语义检索该干的活)")
    void ignoresPlainNumbersAndWords() {
        assertTrue(PreciseTermSupport.extract("新人优惠券是多少钱").isEmpty(), "纯数字不该被挑出来");
        assertTrue(PreciseTermSupport.extract("怎么加入星球").isEmpty(), "纯中文不该被挑出来");
        assertTrue(PreciseTermSupport.extract("Spring Boot 怎么配置").isEmpty(), "纯字母不该被挑出来");
    }

    @Test
    @DisplayName("大小写不同的同一个词 → 只留一个")
    void dedupesCaseInsensitively() {
        assertEquals(List.of("A3052"), PreciseTermSupport.extract("A3052 和 a3052 有什么区别"));
    }

    @Test
    @DisplayName("空问题 / null → 空列表")
    void handlesEmptyInput() {
        assertTrue(PreciseTermSupport.extract(null).isEmpty());
        assertTrue(PreciseTermSupport.extract("").isEmpty());
        assertTrue(PreciseTermSupport.extract("   ").isEmpty());
    }

    @Test
    @DisplayName("一次最多取 5 个词")
    void capsTheNumberOfTerms() {
        List<String> terms = PreciseTermSupport.extract("A3052 B3052 C3052 D3052 E3052 F3052");
        assertEquals(5, terms.size(), "最多取 5 个,实际 " + terms.size());
    }
}
