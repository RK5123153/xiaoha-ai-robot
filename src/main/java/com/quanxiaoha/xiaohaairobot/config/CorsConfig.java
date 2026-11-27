package com.quanxiaoha.xiaohaairobot.config;

import org.springframework.context.annotation.Configuration;
import org.springframework.web.servlet.config.annotation.CorsRegistry;
import org.springframework.web.servlet.config.annotation.WebMvcConfigurer;

/**
 * 跨域(CORS)配置 —— 让浏览器前端能跨源调用本服务。
 *
 * <p>⚠️ originPatterns 用 {@code *} 时,响应里不会带 Access-Control-Allow-Credentials
 * (生产环境别写 {@code *} 的理由见 {@link CorsProperties})。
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
                // ⚠️ 跨源响应里,只有 exposedHeaders 列出的头浏览器 JS 才读得到;
                //    不在这里声明的话,前端拿不到 X-Request-Id(请求追踪 ID 就白发了)。
                .exposedHeaders(props.getExposedHeaders().toArray(new String[0]))
                .allowCredentials(props.isAllowCredentials())
                .maxAge(props.getMaxAgeSeconds());
    }
}
