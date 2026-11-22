package com.quanxiaoha.xiaohaairobot.config;

import io.modelcontextprotocol.client.transport.HttpClientStreamableHttpTransport;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.ai.mcp.customizer.McpClientCustomizer;
import org.springframework.stereotype.Component;

import java.net.http.HttpRequest;
import java.util.List;

/**
 * 给 Streamable-HTTP 形态的 MCP 连接加认证头。
 *
 * <p>Spring AI 的 {@code spring.ai.mcp.client.streamable-http.connections.*} 只能配地址配不了请求头,
 * 这里用 {@link McpClientCustomizer} 补上;只对 {@code app.mcp.pat-connections} 点名的连接生效。
 */
@Component
public class McpPatAuthCustomizer implements McpClientCustomizer<HttpClientStreamableHttpTransport.Builder> {

    private static final Logger log = LoggerFactory.getLogger(McpPatAuthCustomizer.class);

    private final McpProperties props;

    public McpPatAuthCustomizer(McpProperties props) {
        this.props = props;
    }

    @Override
    public void customize(String name, HttpClientStreamableHttpTransport.Builder builder) {
        List<String> targets = props.getPatConnections();
        if (targets == null || !targets.contains(name)) {
            return;
        }
        String pat = props.getGithubPat();
        if (pat == null || pat.isBlank()) {
            // 没有 PAT 就别加头 —— 让请求原样打过去,由服务器回 401,
            // 报错信息比「带了个空 Authorization 头」更清楚
            log.warn("[mcp] 连接 '{}' 需要 GITHUB_PERSONAL_ACCESS_TOKEN,但没配(不带认证头请求会被 401)", name);
            return;
        }
        builder.requestBuilder(HttpRequest.newBuilder().header("Authorization", "Bearer " + pat));
        log.info("[mcp] 连接 '{}' 已带上 PAT 认证头", name);
    }
}
