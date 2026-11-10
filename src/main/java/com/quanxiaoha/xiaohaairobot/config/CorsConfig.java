package com.quanxiaoha.xiaohaairobot.config;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Configuration;
import org.springframework.web.servlet.config.annotation.CorsRegistry;
import org.springframework.web.servlet.config.annotation.WebMvcConfigurer;

/**
 * 跨域(CORS)配置 —— 让浏览器前端能跨源调用本服务。
 *
 * <p>浏览器出于安全(Same-Origin Policy)默认禁止跨源请求,本类把服务端放开
 * (返回带 Access-Control-Allow-* 头的预检响应),让前端 / 客户端用 fetch / EventSource 调进来。
 *
 * <p><b>各环境的差异</b>(配置项在 {@code application.yml} 与各 profile 文件里):
 * <table border="1">
 *   <caption>环境与 CORS 配置对照</caption>
 *   <tr><th>环境</th><th>allowed-origin-patterns</th><th>说明</th></tr>
 *   <tr><td>dev / local</td><td>{@code *}</td><td>本地开发,前端跑在别的端口/host 上</td></tr>
 *   <tr><td>prod</td><td>{@code ${CORS_ALLOWED_ORIGINS}}</td><td>收紧成具体域名</td></tr>
 * </table>
 *
 * <p>⚠️ 生产环境别偷懒写 {@code *} —— 那等于把接口暴露给任意站点。
 *
 * <p>另外两个开关:
 * <ul>
 *   <li>{@code allowCredentials} —— 允许带 Cookie。开启后 originPatterns 不能用 * ,
 *       但写 * 时 Spring 会用反射重写(允许所有 origin 但响应里不回
 *       Access-Control-Allow-Credentials,见 Spring CORS 实现)</li>
 *   <li>{@code maxAgeSeconds} —— 预检请求缓存时长,减少 OPTIONS 噪音</li>
 * </ul>
 */
@Configuration
public class CorsConfig implements WebMvcConfigurer {

    /**
     * 允许的来源,逗号分隔。{@code *} 表示不限制。
     *
     * <p>Spring 的 String → String[] 转换按逗号切分,所以
     * {@code app.cors.allowed-origin-patterns: "https://a.com,https://b.com"}
     * 会变成两个 pattern。
     */
    @Value("${app.cors.allowed-origin-patterns:*}")
    private String[] allowedOriginPatterns;

    /** 允许的 HTTP 方法,逗号分隔。 */
    @Value("${app.cors.allowed-methods:GET,POST,PUT,DELETE,OPTIONS}")
    private String[] allowedMethods;

    /** 是否允许携带 Cookie / 认证信息。 */
    @Value("${app.cors.allow-credentials:true}")
    private boolean allowCredentials;

    /** 预检请求缓存时长(秒)。 */
    @Value("${app.cors.max-age-seconds:3600}")
    private long maxAgeSeconds;

    @Override
    public void addCorsMappings(CorsRegistry registry) {
        registry.addMapping("/**") // 匹配所有路径
                .allowedOriginPatterns(allowedOriginPatterns)
                .allowedMethods(allowedMethods)
                .allowedHeaders("*") // 允许所有请求头
                .allowCredentials(allowCredentials)
                .maxAge(maxAgeSeconds);
    }
}
