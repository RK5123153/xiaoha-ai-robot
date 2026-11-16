package com.quanxiaoha.xiaohaairobot.config;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.stereotype.Component;

/**
 * 文生图的配置 —— 对应 {@code app.image-generation.*}。
 */
@Component
@ConfigurationProperties(prefix = "app.image-generation")
public class ImageGenerationProperties {

    /** 默认用哪个 provider 的图片模型(要在 {@code app.models.<provider>.image} 里配过) */
    private String defaultProvider = "minimax";

    /**
     * 是否把生成的图下载到本地保存。
     *
     * <p>关掉的话只返回厂商的临时链接(24 小时后失效)。
     */
    private boolean persist = true;

    public String getDefaultProvider() {
        return defaultProvider;
    }

    public void setDefaultProvider(String defaultProvider) {
        this.defaultProvider = defaultProvider;
    }

    public boolean isPersist() {
        return persist;
    }

    public void setPersist(boolean persist) {
        this.persist = persist;
    }
}
