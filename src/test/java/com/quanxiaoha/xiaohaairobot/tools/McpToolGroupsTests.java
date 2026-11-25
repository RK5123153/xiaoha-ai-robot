package com.quanxiaoha.xiaohaairobot.tools;

import com.quanxiaoha.xiaohaairobot.config.McpProperties;
import com.quanxiaoha.xiaohaairobot.config.ToolProperties;
import io.modelcontextprotocol.client.McpSyncClient;
import io.modelcontextprotocol.spec.McpSchema;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * {@link McpToolGroups} 的单元测试 —— 重点是「依赖 PAT 的连接没 PAT 时怎么办」。
 *
 * <p>⚠️ 这个行为直接决定「聊天时会不会弹浏览器」:
 * 官方 GitHub MCP Server 没有 PAT 会走 OAuth 浏览器登录,模型一调工具就弹浏览器
 * 把用户正在看的窗口抢走(token 只存在内存里,服务重启后必再弹一次)。
 * 所以没 PAT 时<b>不能把这组工具挂给模型</b>。
 */
class McpToolGroupsTests {

    /** 造一个「连上了、连接名叫 github」的假 MCP 客户端 */
    private static McpSyncClient fakeGithubClient() {
        McpSyncClient client = mock(McpSyncClient.class);
        when(client.getClientInfo()).thenReturn(
                new McpSchema.Implementation("github-mcp-server", "github", "2.2.0", null, null, null));
        when(client.getServerInfo()).thenReturn(
                new McpSchema.Implementation("github-mcp-server", null, "2.2.0", null, null, null));
        when(client.isInitialized()).thenReturn(true);
        when(client.listTools()).thenReturn(new McpSchema.ListToolsResult(List.of(), null, null));
        return client;
    }

    /** 配置:PAT 空 / 有 */
    private static McpProperties mcpProps(String pat) {
        McpProperties props = new McpProperties();
        props.setGithubPat(pat);
        props.setPatConnections(List.of("github", "github-remote"));
        return props;
    }

    private static McpToolGroups groups(McpProperties mcpProps) {
        ToolProperties toolProps = new ToolProperties();
        return new McpToolGroups(List.of(fakeGithubClient()), null, toolProps, null, mcpProps);
    }

    @Test
    @DisplayName("依赖 PAT 的连接没配 PAT → 不把这组工具挂给模型(否则模型一调就弹浏览器)")
    void skipsPatDependentGroupWithoutPat() {
        McpToolGroups groups = groups(mcpProps(""));

        assertTrue(groups.groupNames().isEmpty(),
                "没 PAT 时 github 这一组不该挂上去,实际:" + groups.groupNames());
        assertTrue(groups.toolCallback("search_repositories") == null,
                "工具也不该出现在单个工具表里");
    }

    @Test
    @DisplayName("没 PAT 时 → skipped() 要记下原因(前端要靠它把按钮显示成灰色并说明原因)")
    void recordsWhyGroupWasSkipped() {
        McpToolGroups groups = groups(mcpProps("  "));

        assertTrue(groups.skipped().containsKey("github"),
                "跳过的分组要记下来,实际:" + groups.skipped());
        String reason = groups.skipped().get("github");
        assertTrue(reason.contains("GITHUB_PERSONAL_ACCESS_TOKEN"),
                "原因要说清缺什么,实际:" + reason);
        assertTrue(reason.contains("浏览器"),
                "原因要说清后果(弹浏览器),实际:" + reason);
    }

    @Test
    @DisplayName("配了 PAT → 这一组照常挂上,不进 skipped")
    void keepsGroupWhenPatConfigured() {
        McpToolGroups groups = groups(mcpProps("ghp_test_token"));

        assertFalse(groups.skipped().containsKey("github"),
                "配了 PAT 就不该被跳过,实际:" + groups.skipped());
        assertTrue(groups.groupNames().contains("github"),
                "配了 PAT 时 github 这一组要正常挂上,实际:" + groups.groupNames());
    }

    @Test
    @DisplayName("不在 pat-connections 里的连接 → 不受 PAT 影响(比如高德地图)")
    void otherConnectionsAreNotAffected() {
        McpSyncClient amap = mock(McpSyncClient.class);
        when(amap.getClientInfo()).thenReturn(
                new McpSchema.Implementation("amap-maps", "amap", "0.1.0", null, null, null));
        when(amap.getServerInfo()).thenReturn(
                new McpSchema.Implementation("mcp-server/amap-maps", null, "0.1.0", null, null, null));
        when(amap.isInitialized()).thenReturn(true);
        when(amap.listTools()).thenReturn(new McpSchema.ListToolsResult(List.of(), null, null));

        ToolProperties toolProps = new ToolProperties();
        McpToolGroups groups = new McpToolGroups(List.of(amap), null, toolProps, null, mcpProps(""));

        assertTrue(groups.groupNames().contains("amap"),
                "高德地图不依赖 PAT,不能被连累,实际:" + groups.groupNames());
        assertFalse(groups.skipped().containsKey("amap"));
    }
}
