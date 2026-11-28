package com.quanxiaoha.xiaohaairobot.config;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.stereotype.Component;

/**
 * 「模型没给出正文」时的自动重试配置 —— 对应 {@code app.chat-retry.*}。
 *
 * <p>目前只针对一种情况:{@code finishReason=pause_turn}(厂商把这一轮挂起,
 * 实测多发生在联网搜索之后、模型正在组织答案时被打断)。
 * Anthropic 协议里 {@code pause_turn} 的标准处理就是「把同一个请求再发一次」,
 * 所以这里做的就是这件事 —— 见 {@code ChatContentSupport#isPausedTurn}。
 */
@Component
@ConfigurationProperties(prefix = "app.chat-retry")
public class ChatRetryProperties {

    /**
     * 遇到 {@code pause_turn} 时,总共最多试几次(<b>含第一次</b>)。
     *
     * <p>2 = 第一次被挂起就自动重发一次。1 = 不重试(恢复成旧行为)。
     *
     * <p>⚠️ 每多试一次都是真金白银:联网搜索按量计费,重试会把搜索再跑一遍。
     * 实测同一个问题重发一次通常就能答出来,所以默认给到 2;要是发现某个问题
     * 稳定被挂起,把这个值调大比让用户反复重问省事。
     */
    private int pauseTurnAttempts = 2;

    public int getPauseTurnAttempts() {
        return pauseTurnAttempts;
    }

    public void setPauseTurnAttempts(int pauseTurnAttempts) {
        this.pauseTurnAttempts = pauseTurnAttempts;
    }
}
