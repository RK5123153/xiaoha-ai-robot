package com.quanxiaoha.xiaohaairobot.tools;

import com.quanxiaoha.xiaohaairobot.config.ToolProperties;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.ai.tool.ToolCallback;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * 工具注册表 —— 收集项目里所有的 {@link AiTool},并按短名对外提供。
 *
 * <p><b>它是「工具」的目录</b>:URL 参数 {@code ?tools=datetime,weather} 就是拿它来解析的。
 *
 * <p><b>加新工具不用改这里</b>:写一个 {@code @Component} 实现 {@link AiTool} 就行,
 * 启动时 Spring 把所有 {@link AiTool} bean 注入进来,自动出现在工具清单里
 * (和本项目「加 alias 不用改 Java」的思路一致)。
 *
 * <p><b>默认开哪些工具</b>由 {@code app.tools.default-tools} 决定(默认 {@code datetime}):
 * 模型的知识有截止日期,不给它「取当前时间」的工具,它就只能回一句
 * 「我无法读取实时日期」—— 那正是聊天界面里最常见的无厘头回答。
 * 调用方仍可用 {@code ?tools=} 覆盖(见 {@link #resolve(String)})。
 *
 * <p><b>MCP 工具</b>比较特殊:它们不是本项目的类,而是 MCP Server 那边声明的
 * (高德地图的天气/IP 定位/周边搜索、QQ 信息的查 QQ 号……)。
 * 由 {@link McpToolGroups} 按「一个 MCP Server 一组」登记 ——
 * {@code ?tools=amap} 打开高德那一组,{@code ?tools=qq} 打开 QQ 那一组,
 * 也可以精确点名单个工具({@code ?tools=getQQInfo})。
 */
@Component
public class ToolRegistry {

    private static final Logger log = LoggerFactory.getLogger(ToolRegistry.class);

    /** 显式关闭本次请求的全部工具 */
    private static final String NONE = "none";

    /** key = 工具短名,value = 工具实例。LinkedHashMap 保留注册顺序,清单输出更稳定 */
    private final Map<String, AiTool> tools = new LinkedHashMap<>();

    /** 默认开哪些工具(app.tools.default-tools) */
    private final ToolProperties props;

    /** MCP 服务器分组(每个 MCP Server 一组) */
    private final McpToolGroups mcpGroups;

    /**
     * Spring 会把所有 {@link AiTool} bean 收集成 List 注入进来 —— 加工具不用改本类。
     *
     * @param toolBeans  本地工具
     * @param props      默认工具配置
     * @param mcpGroups  MCP 服务器分组(MCP 客户端没启用时是空的)
     */
    public ToolRegistry(List<AiTool> toolBeans, ToolProperties props, McpToolGroups mcpGroups) {
        this.props = props;
        this.mcpGroups = mcpGroups;

        for (AiTool tool : toolBeans) {
            AiTool old = tools.put(tool.toolName(), tool);
            if (old != null) {
                // 两个工具同名 → 后注册的会把先注册的顶掉,模型只会看到一个,很难查
                throw new IllegalStateException("工具名重复:" + tool.toolName()
                        + "(" + old.getClass().getSimpleName() + " 与 " + tool.getClass().getSimpleName() + ")");
            }
        }

        log.info("[tool-registry] 已注册 {} 个本地工具: {};MCP 分组: {};默认开启: {}",
                tools.size(), tools.keySet(), mcpGroups.groupNames(), props.getDefaultTools());
    }

    /**
     * 解析 {@code ?tools=} 参数,返回要交给模型的工具对象列表。
     *
     * <p>支持:
     * <ul>
     *   <li>{@code datetime} —— 只要日期时间工具</li>
     *   <li>{@code datetime,weather} —— 两个都要(逗号分隔,空格会被忽略)</li>
     *   <li>{@code amap} —— 高德地图 MCP 工具(天气 / IP 定位 / 周边搜索……)</li>
     *   <li>{@code all} —— 全部工具都开</li>
     *   <li>{@code none} —— <b>一个都不开</b>(本次请求显式关闭工具)</li>
     *   <li>不传 / 空 —— 用配置的默认工具({@code app.tools.default-tools})</li>
     * </ul>
     *
     * @param spec URL 里的 {@code tools} 参数
     * @return 工具对象列表(可以直接丢给 {@code ChatClient.prompt().tools(...)})
     * @throws IllegalArgumentException 工具名不存在(会被全局异常处理器翻译成 400)
     */
    public List<Object> resolve(String spec) {
        if (spec == null || spec.isBlank()) {
            // 没点名 → 走默认工具(默认是 datetime,让「今天几号」这类问题能直接答对)
            // ⚠️ 默认工具是「尽力而为」:配了但这台机器上没这个工具(比如 MCP 没连上)时
            //    **跳过它**,不能报错 —— 否则一个附加工具会让所有对话直接 400。
            return resolveNames(props.getDefaultTools(), true);
        }
        if (NONE.equalsIgnoreCase(spec.trim())) {
            return List.of();
        }
        // 显式点名 = 用户明确要的:找不到就是错误,该报错
        return resolveNames(List.of(spec.split(",")), false);
    }

    /**
     * 按名字列表挑工具。
     *
     * <p>用 Set 收集「要开哪些工具」,天然去重:
     * ⚠️ 同一个工具注册两次会被 Spring AI 直接拒绝
     *    (ToolCallingChatOptions.validateToolCallbacks → "Multiple tools with the same name"),
     *    所以 "datetime,all" 这种写法必须在这里就折叠掉。
     */
    private List<Object> resolveNames(List<String> names, boolean lenient) {
        Set<String> picked = new LinkedHashSet<>();
        for (String raw : names) {
            if (raw == null) {
                continue;
            }
            String trimmed = raw.trim();
            if (trimmed.isEmpty()) {
                continue;
            }
            String lower = trimmed.toLowerCase(Locale.ROOT);
            if ("all".equals(lower)) {
                picked.addAll(tools.keySet());
                picked.addAll(mcpGroups.groupNames());
                continue;
            }
            if (NONE.equals(lower)) {
                picked.clear();
                continue;
            }
            String canonical = canonicalName(trimmed);
            if (canonical == null) {
                if (lenient) {
                    // 默认工具在这台机器上不存在(比如 MCP Server 没连上)→ 跳过,不报错
                    log.warn("[tool-registry] 默认工具 '{}' 当前不可用,已跳过(可用工具:{})",
                            trimmed, String.join(", ", availableNames()));
                    continue;
                }
                throw new IllegalArgumentException("未知的工具名:" + trimmed
                        + ",可用工具:" + String.join(", ", availableNames())
                        + "。如果它是个 MCP 服务器分组名,检查 spring.ai.mcp.client.enabled 是否打开、"
                        + "以及那个 MCP Server 是否在运行");
            }
            picked.add(canonical);
        }

        // 按「注册顺序」输出,保证同一组工具发给模型时的顺序是稳定的
        List<Object> resolved = new ArrayList<>();
        tools.values().stream()
                .filter(t -> picked.contains(t.toolName()))
                .forEach(resolved::add);
        // MCP:整组给(它内部就是那个服务器的全部工具),或者精确点名单个工具
        for (String name : picked) {
            McpToolGroups.Group group = mcpGroups.group(name);
            if (group != null) {
                resolved.add(group.provider());
                continue;
            }
            ToolCallback callback = mcpGroups.toolCallback(name);
            if (callback != null) {
                resolved.add(callback);
            }
        }
        return resolved;
    }

    /**
     * 把用户写的工具名解析成「注册表里的正式名字」,找不到返回 null。
     *
     * <p>⚠️ <b>不能一律转小写</b>:MCP Server 自己的工具名是大小写敏感的
     * (QQ 那个服务器的工具叫 {@code getQQInfo},转小写就变成 {@code getqqinfo} —— 找不到)。
     * 所以先按原样找,找不到再退一步用小写找(容忍用户手滑打成小写)。
     */
    private String canonicalName(String raw) {
        if (tools.containsKey(raw)) {
            return raw;
        }
        if (mcpGroups.group(raw) != null) {
            return raw;
        }
        if (mcpGroups.toolCallback(raw) != null) {
            return raw;
        }
        String lower = raw.toLowerCase(Locale.ROOT);
        if (tools.containsKey(lower)) {
            return lower;
        }
        if (mcpGroups.group(lower) != null) {
            return lower;
        }
        if (mcpGroups.toolCallback(lower) != null) {
            return lower;
        }
        return null;
    }

    /**
     * 一个工具的清单条目 —— {@code GET /v2/ai/tools} 的返回结构。
     *
     * @param name           短名,发请求时用它({@code ?tools=datetime,amap})
     * @param label          中文标签,前端做按钮标签用
     * @param description    说明(模型的 {@code @Tool(description)} 和这个不是一回事,这个是给人看的)
     * @param impl           实现类(本地工具)/ "MCP(高德地图)"(MCP 工具)—— 排查时用
     * @param defaultEnabled 默认是不是开着(前端据此预先勾选)
     */
    public record ToolInfo(String name,
                           String label,
                           String description,
                           String impl,
                           boolean defaultEnabled) {
    }

    /**
     * 工具清单 —— 给 {@code GET /v2/ai/tools} 用(前端拿它做工具开关)。
     *
     * <p>⚠️ <b>{@code defaultEnabled} 是给前端「诚实」用的</b>:
     * 前端要把默认开启的工具预先勾上,否则用户看到的勾选状态和实际生效的工具对不上。
     */
    public List<ToolInfo> describe() {
        Set<String> defaults = new LinkedHashSet<>();
        for (String name : props.getDefaultTools()) {
            if (name != null) {
                defaults.add(name.trim().toLowerCase(Locale.ROOT));
            }
        }
        List<ToolInfo> out = new ArrayList<>(tools.size() + mcpGroups.groupNames().size());
        tools.forEach((name, tool) -> out.add(new ToolInfo(
                name,
                tool.toolLabel(),
                tool.toolDescription(),
                tool.getClass().getSimpleName(),
                defaults.contains(name))));
        mcpGroups.groups().forEach((name, group) -> out.add(new ToolInfo(
                name,
                group.label(),
                "MCP Server(" + group.serverName() + ")提供的工具:" + String.join(", ", group.toolNames()),
                "MCP(" + name + ")",
                defaults.contains(name))));
        return out;
    }

    /** 已注册的工具数量(本地工具,不含 MCP) */
    public int size() {
        return tools.size();
    }

    /** 所有可用的工具名(报错时列给调用方看) */
    private List<String> availableNames() {
        List<String> names = new ArrayList<>(tools.keySet());
        names.addAll(mcpGroups.groupNames());
        // ⚠️ 单个 MCP 工具名可能有十几个,全列出来报错消息会长得没法看 —— 列前几个 + 省略号
        List<String> mcpToolNames = mcpGroups.knownToolNames();
        if (!mcpToolNames.isEmpty()) {
            int show = Math.min(5, mcpToolNames.size());
            names.add(String.join(", ", mcpToolNames.subList(0, show))
                    + (mcpToolNames.size() > show ? " 等 " + mcpToolNames.size() + " 个 MCP 工具" : ""));
        }
        return names;
    }
}
