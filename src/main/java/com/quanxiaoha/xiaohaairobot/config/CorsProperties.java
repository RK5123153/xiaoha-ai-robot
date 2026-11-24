package com.quanxiaoha.xiaohaairobot.config;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.stereotype.Component;

import java.util.List;

/**
 * 跨域(CORS)配置 —— 对应 {@code app.cors.*}。
 *
 * <p>不用 {@code @Value}:来源/方法都是列表,只能靠「逗号分隔字符串 → String[]」隐式转换,写错分隔符不报错。
 */
@Component
@ConfigurationProperties(prefix = "app.cors")
public class CorsProperties {

    /**
     * 允许的来源,{@code *} 表示不限制。
     *
     * <p>⚠️ 生产环境别写 {@code *} —— 那等于把接口暴露给任意站点。
     */
    private List<String> allowedOriginPatterns = List.of("*");

    /** 允许的 HTTP 方法 */
    private List<String> allowedMethods = List.of("GET", "POST", "PUT", "DELETE", "OPTIONS");

    /** 是否允许携带 Cookie / 认证信息 */
    private boolean allowCredentials = true;

    /**
     * 允许浏览器 JS 读取的响应头(跨源时只有列在这里的头才读得到)。
     *
     * <p>默认带上 {@code X-Request-Id} —— 那是请求追踪 ID(见 {@code RequestTraceIdFilter}),
     * 前端报错时把它显示出来,后端拿它一 grep 就能定位那一次请求的日志。
     */
    private List<String> exposedHeaders = List.of("X-Request-Id");

    /** 预检请求缓存时长(秒),减少 OPTIONS 噪音 */
    private long maxAgeSeconds = 3600;

    public List<String> getAllowedOriginPatterns() {
        return allowedOriginPatterns;
    }

    public void setAllowedOriginPatterns(List<String> allowedOriginPatterns) {
        this.allowedOriginPatterns = allowedOriginPatterns;
    }

    public List<String> getAllowedMethods() {
        return allowedMethods;
    }

    public void setAllowedMethods(List<String> allowedMethods) {
        this.allowedMethods = allowedMethods;
    }

    public boolean isAllowCredentials() {
        return allowCredentials;
    }

    public void setAllowCredentials(boolean allowCredentials) {
        this.allowCredentials = allowCredentials;
    }

    public List<String> getExposedHeaders() {
        return exposedHeaders;
    }

    public void setExposedHeaders(List<String> exposedHeaders) {
        this.exposedHeaders = exposedHeaders;
    }

    public long getMaxAgeSeconds() {
        return maxAgeSeconds;
    }

    public void setMaxAgeSeconds(long maxAgeSeconds) {
        this.maxAgeSeconds = maxAgeSeconds;
    }
}
