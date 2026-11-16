package com.quanxiaoha.xiaohaairobot.config;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.stereotype.Component;

/**
 * SSE 相关配置 —— 对应 {@code app.sse.*}。
 *
 * <p>抽出来的原因:{@code app.sse-timeout-ms} 原来在 <b>6 个控制器</b>里各写一遍
 * {@code @Value("${app.sse-timeout-ms:300000}")}。改一次默认值要改 6 个文件,
 * 而且谁漏改谁就悄悄用了不同的超时。
 */
@Component
@ConfigurationProperties(prefix = "app.sse")
public class SseProperties {

    /**
     * SSE 整条流的超时(毫秒)。
     *
     * <p><b>这是整条流的总时限,不是空闲时限</b>:模型先思考再吐字,中间可能一两分钟不出 chunk,
     * 超时值太小会把流掐断 → 前端看到「连接错误」而不是内容。
     */
    private long timeoutMs = 300000;

    public long getTimeoutMs() {
        return timeoutMs;
    }

    public void setTimeoutMs(long timeoutMs) {
        this.timeoutMs = timeoutMs;
    }
}
