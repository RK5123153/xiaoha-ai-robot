package com.quanxiaoha.xiaohaairobot.config;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.stereotype.Component;

/**
 * 图生视频的配置 —— 对应 {@code app.video.*}。
 *
 * <p>抽出来的原因:这四项原来在控制器里各写一遍 {@code @Value},
 * 而且「同一个能力域的配置被拆到 config 包和 support 包两处」——
 * 现在统一放这里,一眼能看到这个能力有哪些开关。
 */
@Component
@ConfigurationProperties(prefix = "app.video")
public class VideoProperties {

    /** 默认用哪个 provider 的视频模型(要在 {@code app.models.<provider>.video} 里配过) */
    private String defaultProvider = "minimax";

    /** 不传图片时用哪张图当首帧 */
    private String defaultImage = "classpath:images/multimodal-test.jpg";

    /** 轮询间隔(秒)—— SSE 推进度时隔多久问一次厂商 */
    private int pollIntervalSeconds = 5;

    /**
     * 最多轮询多久(秒)—— 超过就放弃(别让 SSE 连接一直挂着)。
     *
     * <p>视频生成本来就慢(实测 6 秒的片子要 154~270 秒),这个值要留够余量。
     */
    private int maxPollSeconds = 900;

    public String getDefaultProvider() {
        return defaultProvider;
    }

    public void setDefaultProvider(String defaultProvider) {
        this.defaultProvider = defaultProvider;
    }

    public String getDefaultImage() {
        return defaultImage;
    }

    public void setDefaultImage(String defaultImage) {
        this.defaultImage = defaultImage;
    }

    public int getPollIntervalSeconds() {
        return pollIntervalSeconds;
    }

    public void setPollIntervalSeconds(int pollIntervalSeconds) {
        this.pollIntervalSeconds = pollIntervalSeconds;
    }

    public int getMaxPollSeconds() {
        return maxPollSeconds;
    }

    public void setMaxPollSeconds(int maxPollSeconds) {
        this.maxPollSeconds = maxPollSeconds;
    }
}
