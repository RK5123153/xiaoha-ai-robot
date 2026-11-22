package com.quanxiaoha.xiaohaairobot.tools;

import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * 工具调用预算 —— 「一次请求里最多调几次工具」。
 *
 * <p><b>为什么需要它</b>:工具调用是一个「模型 → 工具 → 模型 → 工具 …」的循环,
 * 循环次数由模型说了算。工具一旦开始报错(上游限流、接口挂了、key 失效),
 * 模型往往**不会停**,而是换个参数再试 —— 于是:
 * <ul>
 *   <li>每次调用都等上游超时(比如 MCP 的 100 秒)→ 一个请求能拖好几分钟</li>
 *   <li>最后超出 SSE 的 5 分钟总时限,前端只看到一个「超时」</li>
 * </ul>
 * 实例:GitHub 的匿名 API 配额(60 次/小时)被打满后,每次工具调用都返回
 * {@code Permission Denied: API rate limit exceeded},模型连转 7 轮,
 * 请求跑了 280 秒还没完。
 *
 * <p><b>怎么解决</b>:给本次请求一个「预算」,用完就告诉模型
 * 「别再调工具了,直接用已有信息回答」—— 模型收到这句通常就会收尾。
 *
 * <p><b>预算怎么带到工具里</b>:走 {@code ToolContext}(每次工具调用都会带),
 * 计数对象由控制器在每次请求时新建 —— 所以预算天然是「按请求」的,不会串味。
 */
public final class ToolCallBudget {

    /**
     * ToolContext 里的 key。
     *
     * <p>⚠️ 这个 map 会被 MCP 客户端当成「meta」发给 MCP Server,
     * 所以别往里放敏感信息(计数对象无所谓)。
     */
    public static final String CONTEXT_KEY = "xiaoha-ai-robot.tool-call-budget";

    /** 计数为负 = 不限次数 */
    private static final int UNLIMITED = -1;

    /** 计数器:次数预算 + 起始时间(时间预算要用) */
    private static final class Budget {
        private final java.util.concurrent.atomic.AtomicInteger remaining;
        private final long startedAt = System.currentTimeMillis();
        private final long maxMillis;

        Budget(int maxCalls, long maxMillis) {
            this.remaining = new java.util.concurrent.atomic.AtomicInteger(maxCalls <= 0 ? UNLIMITED : maxCalls);
            this.maxMillis = maxMillis;
        }
    }

    private ToolCallBudget() {
    }

    /**
     * 为一次请求造一个预算。
     *
     * @param maxCalls 最多允许几次工具调用(&lt;=0 表示不限)
     * @return 放进 ToolContext 的内容
     */
    public static Map<String, Object> newContext(int maxCalls) {
        return newContext(maxCalls, 0);
    }

    /**
     * 为一次请求造一个预算(次数 + 时间)。
     *
     * @param maxCalls  最多允许几次工具调用(&lt;=0 = 不限)
     * @param maxMillis 工具调用的总时限(毫秒,&lt;=0 = 不限)
     */
    public static Map<String, Object> newContext(int maxCalls, int maxMillis) {
        // ⚠️ 用 -1 表示「不限」:计数降到 0 的语义是「预算用完,拦住」,
        //    两者不能共用一个值
        return Map.of(CONTEXT_KEY, new Budget(maxCalls, maxMillis));
    }

    /**
     * 记一次调用,返回「还剩几次」。
     *
     * @param context ToolContext(可能是 null)
     * @return 剩余次数;没有预算(不限)时返回 {@link Integer#MAX_VALUE}
     */
    public static int remaining(Object context) {
        if (context instanceof Budget budget) {
            int current = budget.remaining.get();
            return (current < 0) ? Integer.MAX_VALUE : current;
        }
        return Integer.MAX_VALUE;
    }

    /** 工具调用已经用掉的毫秒数 */
    public static long elapsedMillis(Object context) {
        if (context instanceof Budget budget) {
            return System.currentTimeMillis() - budget.startedAt;
        }
        return 0L;
    }

    /**
     * 记一次调用并返回「是否还能继续调」。
     *
     * @param context ToolContext(可能是 null)
     * @return true = 还能调;false = 预算用完了
     */
    public static boolean tryConsume(Object context) {
        if (context instanceof Budget budget) {
            // 时间预算:工具调用的总耗时超了就不再调了 ——
            // 上游挂着的时候(比如官方 GitHub MCP 没 PAT 时去连 OAuth),
            // 一次调用就能把整个请求的时间吃掉
            if (budget.maxMillis > 0 && System.currentTimeMillis() - budget.startedAt > budget.maxMillis) {
                return false;
            }
            while (true) {
                int current = budget.remaining.get();
                if (current < 0) {
                    return true; // 不限次数
                }
                if (current == 0) {
                    return false; // 预算用完 → 拦住
                }
                if (budget.remaining.compareAndSet(current, current - 1)) {
                    return true;
                }
            }
        }
        // 没有预算(比如直接调 ChatModel 的路径)→ 不限制
        return true;
    }
}
