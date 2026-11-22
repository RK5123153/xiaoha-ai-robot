package com.quanxiaoha.xiaohaairobot.config;

import org.springframework.context.annotation.Configuration;
import org.springframework.web.servlet.config.annotation.CorsRegistry;
import org.springframework.web.servlet.config.annotation.WebMvcConfigurer;

/**
 * 跨域(CORS)配置 —— 让浏览器前端能跨源调用本服务。
 *
 * <p>⚠️ 生产环境别写 {@code *}:等于把接口暴露给任意站点;且 originPatterns 用 {@code *} 时,
 * 响应里不会带 Access-Control-Allow-Credentials。
 */
@Configuration
public class CorsConfig implements WebMvcConfigurer {

    /** CORS 配置(app.cors.*) */
    private final CorsProperties props;

    public CorsConfig(CorsProperties props) {
        this.props = props;
    }

    @Override
    public void addCorsMappings(CorsRegistry registry) {
        registry.addMapping("/**")
                .allowedOriginPatterns(props.getAllowedOriginPatterns().toArray(new String[0]))
                .allowedMethods(props.getAllowedMethods().toArray(new String[0]))
                .allowedHeaders("*")
                .allowCredentials(props.isAllowCredentials())
                .maxAge(props.getMaxAgeSeconds());
    }
}
