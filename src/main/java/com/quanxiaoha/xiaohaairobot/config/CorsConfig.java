package com.quanxiaoha.xiaohaairobot.config;

import org.springframework.context.annotation.Configuration;
import org.springframework.web.servlet.config.annotation.CorsRegistry;
import org.springframework.web.servlet.config.annotation.WebMvcConfigurer;

/**
 * 跨域(CORS)配置 —— 让浏览器前端能跨源调用本服务。
 *
 * <p>浏览器出于安全(Same-Origin Policy)默认禁止跨源请求,本类把服务端放开
 * (返回带 Access-Control-Allow-* 头的预检响应),让前端 / 客户端用 fetch / EventSource 调进来。
 *
 * <p>安全提示:本配置是 dev-友好的全放开:
 * <ul>
 *   <li>{@code allowedOriginPatterns("*")} —— 任何域名都允许。生产环境应改为具体域名(如 https://app.xxx.com)</li>
 *   <li>{@code allowCredentials(true)} —— 允许带 Cookie。开启后 originPatterns 不能用 * ,但我们写的就是 *,so Spring 会用反射重写
 *       (允许所有 origin 但响应里不回 Access-Control-Allow-Credentials,见 Spring CORS 实现)</li>
 *   <li>{@code maxAge(3600)} —— 预检请求 1 小时缓存,减少 OPTIONS 噪音</li>
 * </ul>
 */
@Configuration
public class CorsConfig implements WebMvcConfigurer {

    @Override
    public void addCorsMappings(CorsRegistry registry) {
        registry.addMapping("/**") // 匹配所有路径
                .allowedOriginPatterns("*") // 允许所有域名
                .allowedMethods("GET", "POST", "PUT", "DELETE", "OPTIONS") // 常见方法
                .allowedHeaders("*") // 允许所有请求头
                .allowCredentials(true) // 允许带 Cookie
                .maxAge(3600); // 预检缓存时间(秒)
    }
}
