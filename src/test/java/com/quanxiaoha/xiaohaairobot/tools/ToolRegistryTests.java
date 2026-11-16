package com.quanxiaoha.xiaohaairobot.tools;

import com.quanxiaoha.xiaohaairobot.config.ToolProperties;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.time.LocalDate;
import java.time.format.DateTimeFormatter;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * {@link ToolRegistry} 与 {@link DateTimeTools} 的单元测试 —— <b>不起 Spring 上下文,不烧 token</b>。
 *
 * <p>覆盖的是「肉眼看不出来、出错了很难查」的地方:
 * 工具名解析的大小写/空格容错、默认工具的生效规则、未知工具名的报错内容、
 * 重复工具名的启动期失败、以及日期工具返回的到底是不是「今天」。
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
        };
    }

    /** 默认开启 datetime(和 application.yml 里的配置一致) */
    private static ToolProperties propsWithDefault(String... names) {
        ToolProperties props = new ToolProperties();
        props.setDefaultTools(List.of(names));
        return props;
    }

    private static ToolRegistry registry(ToolProperties props, AiTool... tools) {
        return new ToolRegistry(List.of(tools), props);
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
    @DisplayName("两个工具重名 → 启动期直接失败(后注册的会把先注册的顶掉)")
    void duplicateToolNameFailsFast() {
        ToolProperties props = propsWithDefault();
        assertThrows(IllegalStateException.class,
                () -> registry(props, fakeTool("datetime"), fakeTool("datetime")));
    }

    @Test
    @DisplayName("清单里能看到每个工具的名字和说明")
    void describeListsTools() {
        ToolRegistry registry = registry(propsWithDefault(), fakeTool("datetime"), fakeTool("weather"));

        List<Map<String, String>> list = registry.describe();
        assertEquals(2, list.size());
        assertEquals("datetime", list.get(0).get("name"));
        assertEquals("weather 的说明", list.get(1).get("description"));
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
