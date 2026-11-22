package com.quanxiaoha.xiaohaairobot.tools;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * {@link ToolCallBudget} 的单元测试 —— 不联网。
 *
 * <p>测的是「闸门」的两条语义:预算够用时放行、用完后拦住;以及没有预算时不限流。
 */
class ToolCallBudgetTests {

    @Test
    @DisplayName("预算够用 → 一直放行,次数递减")
    void allowsWithinBudget() {
        Object context = ToolCallBudget.newContext(3).get(ToolCallBudget.CONTEXT_KEY);

        assertTrue(ToolCallBudget.tryConsume(context));
        assertEquals(2, ToolCallBudget.remaining(context));
        assertTrue(ToolCallBudget.tryConsume(context));
        assertEquals(1, ToolCallBudget.remaining(context));
        assertTrue(ToolCallBudget.tryConsume(context));
        assertEquals(0, ToolCallBudget.remaining(context));
    }

    @Test
    @DisplayName("预算用完 → 拦住,不再执行工具")
    void blocksAfterBudgetExhausted() {
        Object context = ToolCallBudget.newContext(2).get(ToolCallBudget.CONTEXT_KEY);

        assertTrue(ToolCallBudget.tryConsume(context));
        assertTrue(ToolCallBudget.tryConsume(context));
        // 第 3 次就该被拦住了
        assertFalse(ToolCallBudget.tryConsume(context));
        assertFalse(ToolCallBudget.tryConsume(context));
        assertEquals(0, ToolCallBudget.remaining(context));
    }

    @Test
    @DisplayName("预算 = 0 → 不限制(一直放行)")
    void zeroMeansUnlimited() {
        Object context = ToolCallBudget.newContext(0).get(ToolCallBudget.CONTEXT_KEY);

        for (int i = 0; i < 20; i++) {
            assertTrue(ToolCallBudget.tryConsume(context), "0 应该表示不限制");
        }
    }

    @Test
    @DisplayName("没有预算对象(别的调用路径)→ 不限制")
    void missingContextMeansUnlimited() {
        assertTrue(ToolCallBudget.tryConsume(null));
        assertEquals(Integer.MAX_VALUE, ToolCallBudget.remaining(null));
        assertTrue(ToolCallBudget.tryConsume("不是计数器"));
    }

    @Test
    @DisplayName("每个请求的预算是独立的(不串味)")
    void budgetsAreIndependent() {
        Map<String, Object> first = ToolCallBudget.newContext(1);
        Map<String, Object> second = ToolCallBudget.newContext(1);

        assertTrue(ToolCallBudget.tryConsume(first.get(ToolCallBudget.CONTEXT_KEY)));
        assertFalse(ToolCallBudget.tryConsume(first.get(ToolCallBudget.CONTEXT_KEY)));
        // 另一个请求的预算还是满的
        assertTrue(ToolCallBudget.tryConsume(second.get(ToolCallBudget.CONTEXT_KEY)));
    }

    @Test
    @DisplayName("计数对象能被 ToolContext 带着走(换个上下文就是另一份预算)")
    void contextHoldsBudget() {
        Object value = ToolCallBudget.newContext(5).get(ToolCallBudget.CONTEXT_KEY);
        assertTrue(value != null, "预算对象要放进 ToolContext");
        // 5 次预算:能用 5 次,第 6 次被拦
        for (int i = 0; i < 5; i++) {
            assertTrue(ToolCallBudget.tryConsume(value));
        }
        assertFalse(ToolCallBudget.tryConsume(value));
    }

    @Test
    @DisplayName("时间预算:超过时限就不再放行(上游挂着时兜底)")
    void timeBudgetBlocksAfterDeadline() throws InterruptedException {
        // 时限设 1 毫秒,睡一会儿让它过去
        Object context = ToolCallBudget.newContext(10, 1).get(ToolCallBudget.CONTEXT_KEY);
        Thread.sleep(20);
        assertFalse(ToolCallBudget.tryConsume(context), "超过时间预算就该拦住");
        assertTrue(ToolCallBudget.elapsedMillis(context) >= 1);
    }
}
