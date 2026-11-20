package com.quanxiaoha.xiaohaairobot.tools;

import com.quanxiaoha.xiaohaairobot.config.ToolProperties;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.ai.mcp.SyncMcpToolCallbackProvider;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.support.DefaultListableBeanFactory;

import java.time.LocalDate;
import java.time.format.DateTimeFormatter;
import java.util.List;


import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * {@link ToolRegistry} 与 {@link DateTimeTools} 的单元测试 —— <b>不起 Spring 上下文,不烧 token</b>。
 *
 * <p>覆盖的是「肉眼看不出来、出错了很难查」的地方:
 * 工具名解析的大小写/空格容错、默认工具的生效规则、MCP 工具在/不在时的行为、
 * 未知工具名的报错内容、重复工具名的启动期失败、以及日期工具返回的到底是不是「今天」。
 */
class ToolRegistryTests {

    /** 造一个假的工具 —— 只关心注册表怎么管它 */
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

    /** MCP 没连上时的 provider(空的) */
    private static ObjectProvider<SyncMcpToolCallbackProvider> noMcp() {
        return new DefaultListableBeanFactory().getBeanProvider(SyncMcpToolCallbackProvider.class);
    }

    /** MCP 连上了时的 provider(里面是空的 client 列表,只关心「有没有这个 bean」) */
    private static ObjectProvider<SyncMcpToolCallbackProvider> withMcp(SyncMcpToolCallbackProvider provider) {
        DefaultListableBeanFactory factory = new DefaultListableBeanFactory();
        factory.registerSingleton("mcpToolCallbacks", provider);
        return factory.getBeanProvider(SyncMcpToolCallbackProvider.class);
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

        // 大写 + 前后空格也要认
        assertEquals(1, registry.resolve(" DateTime ").size());
    }

    @Test
    @DisplayName("不传 / 传空串 → 用配置的默认工具")
    void resolveUsesDefaults() {
        ToolRegistry registry = registry(propsWithDefault("datetime"), fakeTool("datetime"), fakeTool("weather"));

        // 默认工具是 datetime:模型问「今天几号」时能直接答对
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
    @DisplayName("all = 全部工具都开;和别的混着写也不会重复注册")
    void resolveAll() {
        ToolRegistry registry = registry(propsWithDefault(), fakeTool("datetime"), fakeTool("weather"));

        assertEquals(2, registry.resolve("all").size());
        // ⚠️ 同一个工具注册两次会被 Spring AI 直接拒绝("Multiple tools with the same name"),
        //    所以 "datetime,all" 必须在这里折叠成 2 个,不能是 3 个
        assertEquals(2, registry.resolve("datetime,all").size());
        assertEquals(2, registry.resolve("all,datetime").size());
    }

    @Test
    @DisplayName("工具名不存在 → 报错,并把可用工具名列出来")
    void unknownToolNameFails() {
        ToolRegistry registry = registry(propsWithDefault(), fakeTool("datetime"));

        IllegalArgumentException e = assertThrows(IllegalArgumentException.class,
                () -> registry.resolve("bogus"));
        // 报错信息里必须带可用工具名,否则调用方不知道能填什么
        assertTrue(e.getMessage().contains("datetime"), "报错信息里应列出可用工具,实际:" + e.getMessage());
    }

    @Test
    @DisplayName("MCP 没连上时点名 amap → 明确报错,而不是让请求挂掉")
    void mcpUnavailableFailsWithHint() {
        ToolRegistry registry = registry(propsWithDefault(), fakeTool("datetime"));

        IllegalArgumentException e = assertThrows(IllegalArgumentException.class,
                () -> registry.resolve("amap"));
        // 报错要能指导排查:是哪个开关/key/依赖没配
        assertTrue(e.getMessage().contains("AMAP_MAPS_API_KEY"), "报错应提示 API Key,实际:" + e.getMessage());
    }

    @Test
    @DisplayName("MCP 连上了 → amap 解析成 MCP 的工具提供者(整体交给模型)")
    void mcpResolvesToProvider() {
        SyncMcpToolCallbackProvider provider = SyncMcpToolCallbackProvider.builder()
                .mcpClients(List.of())
                .build();
        ToolRegistry registry = new ToolRegistry(List.of(fakeTool("datetime")), propsWithDefault(),
                withMcp(provider));

        List<Object> tools = registry.resolve("amap");
        assertEquals(1, tools.size());
        assertSame(provider, tools.get(0));

        // 和本地工具混着开
        assertEquals(2, registry.resolve("datetime,amap").size());

        // 清单里要能看到 amap
        assertTrue(registry.describe().stream().anyMatch(item -> "amap".equals(item.name())));
    }

    @Test
    @DisplayName("两个工具重名 → 启动期直接失败(后注册的会把先注册的顶掉)")
    void duplicateToolNameFailsFast() {
        ToolProperties props = propsWithDefault();
        assertThrows(IllegalStateException.class,
                () -> registry(props, fakeTool("datetime"), fakeTool("datetime")));
    }

    @Test
    @DisplayName("清单里能看到每个工具的名字、中文标签和默认开启状态")
    void describeListsTools() {
        // 默认只开 datetime
        ToolRegistry registry = registry(propsWithDefault("datetime"), fakeTool("datetime"), fakeTool("weather"));

        List<ToolRegistry.ToolInfo> list = registry.describe();
        assertEquals(2, list.size());
        assertEquals("datetime", list.get(0).name());
        assertEquals("datetime 标签", list.get(0).label());
        assertEquals("weather 的说明", list.get(1).description());
        // ⚠️ defaultEnabled 必须如实反映 app.tools.default-tools ——
        //    前端靠它把「默认开启」的工具预先勾上,状态对不上就是骗用户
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

        // 今天的日期必须出现在返回值里(工具输出的是中文格式:2026年11月16日)
        String expected = LocalDate.now().format(DateTimeFormatter.ofPattern("yyyy年MM月dd日"));
        assertTrue(now.contains(expected), "返回的时间里应包含今天的日期,实际:" + now);
        assertTrue(today.contains(expected), "返回的日期应是今天,实际:" + today);
        assertTrue(now.contains("星期"), "应包含星期几,实际:" + now);
        assertFalse(today.contains(":"), "只要日期,不该带时间,实际:" + today);
    }
}
