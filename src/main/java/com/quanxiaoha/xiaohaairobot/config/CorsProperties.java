package com.quanxiaoha.xiaohaairobot.config;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.stereotype.Component;

import java.util.List;

/**
 * 跨域(CORS)配置 —— 对应 {@code app.cors.*}。
 *
 * <p>用类型化配置而不是 {@code @Value}:来源/方法都是<b>列表</b>,
 * {@code @Value} 绑列表只能靠「逗号分隔字符串 → String[]」这种隐式转换,
 * 写错分隔符不会报错,只会静默变成一个 pattern。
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

    public long getMaxAgeSeconds() {
        return maxAgeSeconds;
    }

    public void setMaxAgeSeconds(long maxAgeSeconds) {
        this.maxAgeSeconds = maxAgeSeconds;
    }
}
