package com.quanxiaoha.xiaohaairobot.config;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.stereotype.Component;

/**
 * 天气查询的配置 —— 对应 {@code app.weather.*}。
 *
 * <p>用 {@code @ConfigurationProperties} 而不是 {@code @Value}:字段多、还要带默认值,
 * 写成绑定类比散落的 {@code @Value} 好维护(和 {@link TtsProperties} 同一套做法)。
 */
@Component
@ConfigurationProperties(prefix = "app.weather")
public class WeatherProperties {

    /**
     * 天气服务的根地址。
     *
     * <p>默认用 <b>wttr.in</b>:不用申请 key、不用注册,直接 GET 就能拿到 JSON。
     * 它是给「给模型装个工具」这种演示场景准备的,换正式商用接口时改这里 + 改
     * {@link WeatherClient} 的解析逻辑即可(工具层不用动)。
     */
    private String baseUrl = "https://wttr.in";

    /** 查询超时(秒)。天气服务偶尔会慢,没有超时就是无限期挂着。 */
    private int timeoutSeconds = 15;

    /**
     * 用户没说城市时的默认城市。
     *
     * <p>模型调用工具时如果没给城市参数,就用这个兜底 —— 总比让模型自己编一个城市强。
     */
    private String defaultCity = "北京";

    /**
     * 语言参数(传给天气服务)。
     *
     * <p>⚠️ 实测 wttr.in 的 {@code lang=zh} 只影响部分字段,天气描述多数还是英文,
     * 所以 {@link WeatherClient} 里按 WMO 天气码自己映射中文,这个参数只是锦上添花。
     */
    private String lang = "zh";

    public String getBaseUrl() { return baseUrl; }
    public void setBaseUrl(String baseUrl) { this.baseUrl = baseUrl; }

    public int getTimeoutSeconds() { return timeoutSeconds; }
    public void setTimeoutSeconds(int timeoutSeconds) { this.timeoutSeconds = timeoutSeconds; }

    public String getDefaultCity() { return defaultCity; }
    public void setDefaultCity(String defaultCity) { this.defaultCity = defaultCity; }

    public String getLang() { return lang; }
    public void setLang(String lang) { this.lang = lang; }
}
