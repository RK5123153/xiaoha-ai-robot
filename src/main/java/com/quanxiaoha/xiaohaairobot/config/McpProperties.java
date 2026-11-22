package com.quanxiaoha.xiaohaairobot.config;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.List;

/**
 * MCP 客户端的补充配置 —— 对应 {@code app.mcp.*}。
 *
 * <p>不用 {@code @Value}:它绑不了 YAML 列表(占位符只能取标量,列表会解析成空串 —— 白名单悄悄失效)。
 */
@Component
@ConfigurationProperties(prefix = "app.mcp")
public class McpProperties {

    /**
     * GitHub Personal Access Token —— 官方 GitHub MCP Server(远程版)的认证凭证
     * ({@code Authorization: Bearer <PAT>},不配的话请求会被 401 挡掉)。
     *
     * <p>⚠️ 别写进配置文件提交上去 —— 用环境变量注入 {@code GITHUB_PERSONAL_ACCESS_TOKEN}。
     */
    private String githubPat = "";

    /**
     * 哪些连接需要带 PAT(填连接名,即 {@code spring.ai.mcp.client.*.connections.<名字>} 里的那个)。
     *
     * <p>默认只有 {@code github-remote} —— 官方 GitHub MCP Server 的远程连接。
     */
    private List<String> patConnections = new ArrayList<>(List.of("github-remote"));

    public String getGithubPat() {
        return githubPat;
    }

    public void setGithubPat(String githubPat) {
        this.githubPat = githubPat;
    }

    public List<String> getPatConnections() {
        return patConnections;
    }

    public void setPatConnections(List<String> patConnections) {
        this.patConnections = patConnections;
    }
}
