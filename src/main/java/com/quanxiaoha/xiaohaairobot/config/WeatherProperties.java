package com.quanxiaoha.xiaohaairobot.config;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.stereotype.Component;

/**
 * 天气查询的配置 —— 对应 {@code app.weather.*};字段多还要带默认值,绑成类型化属性比散落的
 * {@code @Value} 好维护(和 {@link TtsProperties} 同一套做法)。
 */
@Component
@ConfigurationProperties(prefix = "app.weather")
public class WeatherProperties {

    /**
     * 天气服务的根地址(默认 wttr.in,不用 key、不用注册);换正式商用接口时改这里 +
     * 改 {@link WeatherClient} 的解析逻辑即可,工具层不用动。
     */
    private String baseUrl = "https://wttr.in";

    /** 查询超时(秒)。天气服务偶尔会慢,没有超时就是无限期挂着。 */
    private int timeoutSeconds = 15;

    /**
     * 用户没说城市时的默认城市 —— 工具没给城市参数时兜底,总比让模型自己编一个强。
     */
    private String defaultCity = "北京";

    /**
     * 语言参数(传给天气服务)。
     * ⚠️ 实测 wttr.in 的 {@code lang=zh} 只影响部分字段,天气描述多数还是英文,
     * 所以 {@link WeatherClient} 里按 WMO 天气码自己映射中文。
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
