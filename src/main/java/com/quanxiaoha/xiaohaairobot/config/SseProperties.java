package com.quanxiaoha.xiaohaairobot.config;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.stereotype.Component;

/**
 * SSE 相关配置 —— 对应 {@code app.sse.*},统一一处避免各控制器超时值不一致。
 */
@Component
@ConfigurationProperties(prefix = "app.sse")
public class SseProperties {

    /**
     * SSE 整条流的超时(毫秒)—— 是总时限不是空闲时限:模型思考期可能一两分钟不出 chunk,
     * 值太小会把流掐断,前端看到「连接错误」而不是内容。
     */
    private long timeoutMs = 300000;

    public long getTimeoutMs() {
        return timeoutMs;
    }

    public void setTimeoutMs(long timeoutMs) {
        this.timeoutMs = timeoutMs;
    }
}
