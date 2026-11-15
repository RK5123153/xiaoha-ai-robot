package com.quanxiaoha.xiaohaairobot.config;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.List;

/**
 * 多模态(看图说话)的配置 —— 对应 {@code app.multimodal.*}。
 *
 * <p>单独抽一个类而不是在 controller 里用 {@code @Value} 拼:
 * {@code @Value("${app.multimodal.vision-providers:}")} <b>绑不了 YAML 数组</b> ——
 * 属性占位符只能取到标量,YAML 列表会解析成空串,白名单就悄悄失效了
 * (症状:选了纯文本模型也不报错,图片被发给一个收不了图的模型)。
 * {@code @ConfigurationProperties} 才有完整的列表绑定 + 类型转换 + 宽松绑定。
 */
@Component
@ConfigurationProperties(prefix = "app.multimodal")
public class MultimodalProperties {

    /**
     * 多模态默认模型(走 {@link ChatModelRouter} 的路由规则:alias / provider 名 / 完整模型 ID 都行)。
     *
     * <p>不能留空走全局默认 —— 全局默认是 minimax:M3 之外的纯文本模型时发不了图片。
     */
    private String defaultModel;

    /** 不传图片参数时用哪张图(内置示例图) */
    private String defaultImage = "classpath:images/multimodal-test.jpg";

    /**
     * 支持图片输入的 provider 白名单。
     *
     * <p>为空 = 不做校验(什么模型都放行);非空时,选了不在名单里的 provider 直接报 400,
     * 而不是把图片发给一个收不了图的模型、再把厂商的原始错误甩给前端。
     */
    private List<String> visionProviders = new ArrayList<>();

    public String getDefaultModel() {
        return defaultModel;
    }

    public void setDefaultModel(String defaultModel) {
        this.defaultModel = defaultModel;
    }

    public String getDefaultImage() {
        return defaultImage;
    }

    public void setDefaultImage(String defaultImage) {
        this.defaultImage = defaultImage;
    }

    public List<String> getVisionProviders() {
        return visionProviders;
    }

    public void setVisionProviders(List<String> visionProviders) {
        this.visionProviders = visionProviders;
    }
}
