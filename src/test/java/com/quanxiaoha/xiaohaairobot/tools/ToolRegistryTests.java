package com.quanxiaoha.xiaohaairobot.tools;

import com.quanxiaoha.xiaohaairobot.config.ToolProperties;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.ai.mcp.SyncMcpToolCallbackProvider;

import java.time.LocalDate;
import java.time.format.DateTimeFormatter;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;

import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * {@link ToolRegistry} 与 {@link DateTimeTools} 的单元测试 —— 不起 Spring 上下文,不烧 token。
 * <p>覆盖工具名解析容错、默认工具生效规则、MCP 分组解析与缺失时报错、重复工具名启动期失败等。
 */
class ToolRegistryTests {

    /** 造一个假的工具 —— 只需要名字、说明和标签 */
    private static AiTool fakeTool(String name) {
        return new AiTool() {
            @Override
            public String toolName() {
                return name;
            }

            @Override
            public String toolDescription() {
                return name + " 的说明";
            }

            @Override
            public String toolLabel() {
                return name + " 标签";
            }
        };
    }

    /** 默认开启 datetime(和 application.yml 里的配置一致) */
    private static ToolProperties propsWithDefault(String... names) {
        ToolProperties props = new ToolProperties();
        props.setDefaultTools(List.of(names));
        return props;
    }

    /** 没有连上任何 MCP Server 的分组表 */
    private static McpToolGroups noMcp() {
        return new McpToolGroups(List.of(), null, propsWithDefault(), null, null);
    }

    /** 假装有个叫 qq 的 MCP 分组(里面有一个工具 getQQInfo) */
    private static McpToolGroups withMcpGroup() {
        SyncMcpToolCallbackProvider provider = SyncMcpToolCallbackProvider.builder()
                .mcpClients(List.of())
                .build();
        McpToolGroups.Group group = new McpToolGroups.Group("qq", "QQ 信息", "mcp-server-qq",
                List.of("getQQInfo"), provider);
        return new McpToolGroups(Map.of("qq", group));
    }

    private static ToolRegistry registry(ToolProperties props, AiTool... tools) {
        return new ToolRegistry(List.of(tools), props, noMcp());
    }

    @Test
    @DisplayName("按短名解析工具:多个用逗号分隔,大小写和空格都不敏感")
    void resolveByName() {
        ToolRegistry registry = registry(propsWithDefault(), fakeTool("datetime"), fakeTool("weather"));

        List<Object> tools = registry.resolve("datetime,weather");
        assertEquals(2, tools.size());

        assertEquals(1, registry.resolve(" DateTime ").size());
    }

    @Test
    @DisplayName("不传 / 传空串 → 用配置的默认工具")
    void resolveUsesDefaults() {
        ToolRegistry registry = registry(propsWithDefault("datetime"), fakeTool("datetime"), fakeTool("weather"));

        assertEquals(1, registry.resolve(null).size());
        assertEquals(1, registry.resolve("").size());
        assertEquals(1, registry.resolve("  ").size());

        // 默认列表为空 = 纯聊天(一个工具都不开)
        ToolRegistry none = registry(propsWithDefault(), fakeTool("datetime"));
        assertTrue(none.resolve(null).isEmpty());
    }

    @Test
    @DisplayName("none = 本次请求显式一个工具都不开")
    void resolveNone() {
        ToolRegistry registry = registry(propsWithDefault("datetime"), fakeTool("datetime"), fakeTool("weather"));

        assertTrue(registry.resolve("none").isEmpty());
        assertTrue(registry.resolve("NONE").isEmpty());
    }

    @Test
    @DisplayName("默认工具在这台机器上不存在 → 跳过,不报错(附加工具不能把所有对话搞挂)")
    void unavailableDefaultToolIsSkipped() {
        // 默认配了 datetime + qq,但这台机器没连上 qq(没有 MCP 分组)
        ToolRegistry registry = registry(propsWithDefault("datetime", "qq"), fakeTool("datetime"));

        List<Object> tools = registry.resolve(null);
        assertEquals(1, tools.size(), "只应拿到 datetime 这一个");

        // ⚠️ 但「显式点名」不存在 → 必须报错(用户明确要的,不能静默忽略)
        IllegalArgumentException e = assertThrows(IllegalArgumentException.class,
                () -> registry.resolve("qq"));
        assertTrue(e.getMessage().contains("qq"), "报错应点名那个工具,实际:" + e.getMessage());
    }

    @Test
    @DisplayName("all = 全部工具都开;和别的混着写也不会重复注册")
    void resolveAll() {
        ToolRegistry registry = registry(propsWithDefault(), fakeTool("datetime"), fakeTool("weather"));

        assertEquals(2, registry.resolve("all").size());
        // ⚠️ 同一个工具注册两次会被 Spring AI 直接拒绝,所以 "datetime,all" 要折叠成 2 个
        assertEquals(2, registry.resolve("datetime,all").size());
        assertEquals(2, registry.resolve("all,datetime").size());
    }

    @Test
    @DisplayName("工具名不存在 → 报错,并把可用工具名列出来")
    void unknownToolNameFails() {
        ToolRegistry registry = registry(propsWithDefault(), fakeTool("datetime"));

        IllegalArgumentException e = assertThrows(IllegalArgumentException.class,
                () -> registry.resolve("bogus"));
        assertTrue(e.getMessage().contains("datetime"), "报错信息里应列出可用工具,实际:" + e.getMessage());
        // ⚠️ 名字看起来像 MCP 分组时,要提示去查 MCP 的开关和服务有没有起来
        assertTrue(e.getMessage().contains("spring.ai.mcp.client.enabled"), "报错应提示查 MCP 配置,实际:" + e.getMessage());
    }

    @Test
    @DisplayName("MCP 分组名能解析成「那一组工具的提供者」")
    void mcpGroupResolvesToProvider() {
        ToolRegistry registry = new ToolRegistry(List.of(fakeTool("datetime")), propsWithDefault(),
                withMcpGroup());

        List<Object> tools = registry.resolve("qq");
        assertEquals(1, tools.size());
        assertTrue(tools.get(0) instanceof SyncMcpToolCallbackProvider,
                "MCP 分组应解析成 provider,实际:" + tools.get(0));

        assertEquals(2, registry.resolve("datetime,qq").size());

        ToolRegistry.ToolInfo info = registry.describe().stream()
                .filter(i -> "qq".equals(i.name()))
                .findFirst()
                .orElseThrow();
        assertEquals("QQ 信息", info.label());
        assertTrue(info.description().contains("getQQInfo"), "说明里应列出工具名,实际:" + info.description());
    }

    @Test
    @DisplayName("两个工具重名 → 启动期直接失败(后注册的会把先注册的顶掉)")
    void duplicateToolNameFailsFast() {
        ToolProperties props = propsWithDefault();
        assertThrows(IllegalStateException.class,
                () -> registry(props, fakeTool("datetime"), fakeTool("datetime")));
    }

    @Test
    @DisplayName("不可用的 MCP 分组 → 清单里也要列出来(标成不可用 + 写清原因)")
    void describeIncludesUnavailableGroups() {
        // github 这一组连上了但没 PAT → 工具不给模型,但前端要知道「为什么按钮是灰的」
        McpToolGroups groups = new McpToolGroups(Map.of(),
                Map.of("github", "没配 GITHUB_PERSONAL_ACCESS_TOKEN,模型一调就弹浏览器"));
        ToolRegistry registry = new ToolRegistry(List.of(fakeTool("datetime")), propsWithDefault("datetime"), groups);

        ToolRegistry.ToolInfo info = registry.describe().stream()
                .filter(i -> "github".equals(i.name()))
                .findFirst()
                .orElseThrow();

        assertFalse(info.available(), "不可用的分组要标出来,前端据此显示成灰色");
        assertTrue(info.unavailableReason().contains("浏览器"),
                "要写清为什么不可用,实际:" + info.unavailableReason());
        assertFalse(info.defaultEnabled(), "不可用的东西不能默认开启");
    }

    @Test
    @DisplayName("清单里能看到每个工具的名字、中文标签和默认开启状态")
    void describeListsTools() {
        ToolRegistry registry = registry(propsWithDefault("datetime"), fakeTool("datetime"), fakeTool("weather"));

        List<ToolRegistry.ToolInfo> list = registry.describe();
        assertEquals(2, list.size());
        assertEquals("datetime", list.get(0).name());
        assertEquals("datetime 标签", list.get(0).label());
        assertEquals("weather 的说明", list.get(1).description());
        // ⚠️ defaultEnabled 必须如实反映 app.tools.default-tools,前端靠它预先勾选
        assertTrue(list.get(0).defaultEnabled());
        assertFalse(list.get(1).defaultEnabled());
        assertEquals(2, registry.size());
    }

    @Test
    @DisplayName("日期工具返回的确实是「今天」,而且带星期几")
    void dateTimeToolReturnsToday() {
        DateTimeTools tools = new DateTimeTools();

        String now = tools.getCurrentDateTime();
        String today = tools.getCurrentDate();

        // 工具输出的是中文日期格式:2026年11月16日
        String expected = LocalDate.now().format(DateTimeFormatter.ofPattern("yyyy年MM月dd日"));
        assertTrue(now.contains(expected), "返回的时间里应包含今天的日期,实际:" + now);
        assertTrue(today.contains(expected), "返回的日期应是今天,实际:" + today);
        assertTrue(now.contains("星期"), "应包含星期几,实际:" + now);
        assertFalse(today.contains(":"), "只要日期,不该带时间,实际:" + today);
    }
}
