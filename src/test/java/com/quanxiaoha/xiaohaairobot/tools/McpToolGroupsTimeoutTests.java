package com.quanxiaoha.xiaohaairobot.tools;

import com.quanxiaoha.xiaohaairobot.config.McpProperties;
import com.quanxiaoha.xiaohaairobot.config.ToolProperties;
import io.modelcontextprotocol.client.McpSyncClient;
import io.modelcontextprotocol.spec.McpSchema;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.ai.tool.ToolCallback;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * {@link McpToolGroups} 的「单次调用超时」测试。
 *
 * <p>⚠️ 这条行为直接决定「用户等多久」:
 * 工具调用是阻塞的,上游挂起时它会一直等到 SDK 自己的全局超时(100 秒)才返回。
 * 那 100 秒里后端一个字节都不往 SSE 发 —— 用户那边看着就是「页面卡死了」。
 *
 * <p>所以超时必须由应用层按分组给,而且要能在超时后<b>立刻</b>把模型放走。
 */
class McpToolGroupsTimeoutTests {

    /**
     * 造一个「工具会卡住」的假 MCP 客户端。
     *
     * @param connName    连接名(= 分组名)
     * @param toolName    工具名(客户端对外报的名字)
     * @param delayMillis 工具调用要卡多久
     */
    private static McpSyncClient fakeHangingClient(String connName, String toolName, long delayMillis) {
        McpSyncClient client = mock(McpSyncClient.class);
        when(client.getClientInfo()).thenReturn(
                new McpSchema.Implementation("fake-mcp", connName, "1.0.0", null, null, null));
        when(client.getServerInfo()).thenReturn(
                new McpSchema.Implementation("fake-mcp", null, "1.0.0", null, null, null));
        when(client.isInitialized()).thenReturn(true);
        // ⚠️ 建工具回调时 SDK 会读 clientCapabilities,不给就报 "clientCapabilities should not be null"
        when(client.getClientCapabilities()).thenReturn(
                new McpSchema.ClientCapabilities(Map.of(), null, null, null));
        // ⚠️ Tool 的第 4 个参数是 inputSchema(必须是 Map,不能为 null),第 2 个是 title
        McpSchema.Tool tool = new McpSchema.Tool(toolName, null, "假的工具",
                Map.of("type", "object"), null, null, null);
        when(client.listTools()).thenReturn(new McpSchema.ListToolsResult(List.of(tool), null, null));
        when(client.callTool(any())).thenAnswer(invocation -> {
            Thread.sleep(delayMillis);
            return new McpSchema.CallToolResult(
                    List.of(new McpSchema.TextContent("ok")), false, null, null);
        });
        return client;
    }

    private static McpProperties mcpProps() {
        McpProperties props = new McpProperties();
        props.setGithubPat("ghp_test_token");
        props.setPatConnections(List.of("github", "github-remote"));
        return props;
    }

    /** 取这个分组里的第一个工具(不关心工具名有没有被加前缀) */
    private static ToolCallback firstTool(McpToolGroups groups) {
        McpToolGroups.Group group = groups.groups().values().iterator().next();
        String name = group.toolNames().get(0);
        ToolCallback tool = groups.toolCallback(name);
        assertTrue(tool != null, "工具 " + name + " 应该在表里");
        return tool;
    }

    @Test
    @DisplayName("工具挂住 → 按分组的超时一到就返回「别再调了」,不陪着上游一起等")
    void hungToolCallTimesOut() {
        ToolProperties props = new ToolProperties();
        props.setMcpCallTimeoutMillis(Map.of("amap", 300));
        McpToolGroups groups = new McpToolGroups(
                List.of(fakeHangingClient("amap", "maps_weather", 60_000)), null, props, null, mcpProps());

        long start = System.currentTimeMillis();
        String result = firstTool(groups).call("{\"city\":\"北京\"}");
        long cost = System.currentTimeMillis() - start;

        assertTrue(cost < 10_000, "挂住的工具应该在超时内返回,实际用了 " + cost + " ms");
        assertTrue(result.contains("超时"), "要告诉模型「超时了」,实际:" + result);
        assertTrue(result.contains("不要再调用"), "要告诉模型别再重试,实际:" + result);
    }

    @Test
    @DisplayName("分组没单独配超时 → 用默认超时(不是不限)")
    void fallsBackToDefaultTimeout() {
        ToolProperties props = new ToolProperties();
        props.setDefaultMcpCallTimeoutMillis(300);
        // 这个分组没在 mcp-call-timeout-millis 里
        McpToolGroups groups = new McpToolGroups(
                List.of(fakeHangingClient("qq", "getQQInfo", 60_000)), null, props, null, mcpProps());

        long start = System.currentTimeMillis();
        String result = firstTool(groups).call("{}");
        long cost = System.currentTimeMillis() - start;

        assertTrue(cost < 10_000, "应该用默认超时,实际用了 " + cost + " ms");
        assertTrue(result.contains("超时"), "实际:" + result);
    }

    @Test
    @DisplayName("超时之前就返回 → 原样把工具结果给模型")
    void returnsResultWithinTimeout() {
        String result = McpToolGroups.callWithTimeout("maps_weather", 5_000, () -> "今天晴,26 度");

        assertEquals("今天晴,26 度", result);
    }

    @Test
    @DisplayName("工具自己报错 → 原样抛出去(不能被超时层吞掉)")
    void propagatesToolFailure() {
        RuntimeException boom = new IllegalStateException("上游 500");

        RuntimeException thrown = assertThrows(RuntimeException.class,
                () -> McpToolGroups.callWithTimeout("maps_weather", 5_000, () -> {
                    throw boom;
                }));

        assertEquals(boom, thrown, "要抛原来的那个异常,别包一层");
    }

    @Test
    @DisplayName("不配超时(0) → 直接调,不做任何包装")
    void noTimeoutMeansDirectCall() {
        assertEquals("ok", McpToolGroups.callWithTimeout("x", 0, () -> "ok"));
    }
}
