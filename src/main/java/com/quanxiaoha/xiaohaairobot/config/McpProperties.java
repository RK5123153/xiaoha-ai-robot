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
     *
     * <p>⚠️ <b>不配会怎样</b>:官方 GitHub MCP Server 会走 <b>OAuth 浏览器登录</b> ——
     * 模型一调 GitHub 工具就弹浏览器,把用户正在看的窗口抢走;token 只存在内存里,
     * 服务重启后必再弹一次。配了 PAT 就走 PAT(优先级高于 OAuth),一次也不弹。
     */
    private String githubPat = "";

    /**
     * 哪些连接需要带 PAT(填连接名,即 {@code spring.ai.mcp.client.*.connections.<名字>} 里的那个)。
     *
     * <p>默认是 {@code github}(官方版 stdio)和 {@code github-remote}(官方版远程)——
     * 两个都是官方 GitHub MCP Server,没 PAT 都不能用。
     */
    private List<String> patConnections = new ArrayList<>(List.of("github", "github-remote"));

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

    /**
     * 这个连接是不是依赖 PAT。
     *
     * @param connName MCP 连接名
     */
    public boolean requiresPat(String connName) {
        return connName != null && patConnections != null && patConnections.contains(connName);
    }
}
