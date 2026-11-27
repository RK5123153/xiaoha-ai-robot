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
 * 工具注册表 —— 收集项目里所有的 {@link AiTool},并按短名对外提供(URL 参数 {@code ?tools=datetime,weather} 靠它解析)。
 *
 * <p>加工具不用改本类;默认开哪些由 {@code app.tools.default-tools} 决定,MCP 工具由 {@link McpToolGroups} 按 Server 分组登记。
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
     * <p>支持逗号分隔的多个名字、{@code all}(全开)、{@code none}(全关);不传则用配置的默认工具。
     *
     * @param spec URL 里的 {@code tools} 参数
     * @return 工具对象列表(可以直接丢给 {@code ChatClient.prompt().tools(...)})
     * @throws IllegalArgumentException 工具名不存在(会被全局异常处理器翻译成 400)
     */
    public List<Object> resolve(String spec) {
        if (spec == null || spec.isBlank()) {
            // 没点名 → 走默认工具(默认是 datetime)
            // ⚠️ 默认工具「尽力而为」:这台机器上没有就跳过,否则一个附加工具会让所有对话 400。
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
     * <p>⚠️ 用 Set 去重:同一个工具注册两次会被 Spring AI 直接拒绝
     *    (validateToolCallbacks → "Multiple tools with the same name")。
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
     * <p>⚠️ 不能一律转小写:MCP 工具名大小写敏感(如 {@code getQQInfo});先按原样找,找不到再用小写兜底。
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
     * @param name             短名,发请求时用它({@code ?tools=datetime,amap})
     * @param label            中文标签,前端做按钮标签用
     * @param description      说明(模型的 {@code @Tool(description)} 和这个不是一回事,这个是给人看的)
     * @param impl             实现类(本地工具,如 DateTimeTools)/ "MCP(<连接名>)"(MCP 工具,如 "MCP(amap)")—— 排查时用
     * @param defaultEnabled   默认是不是开着(前端据此预先勾选)
     * @param available        现在能不能用 —— 不可用的前端要显示成灰色、不能勾
     * @param unavailableReason 不可用的原因(可用时是 null)—— 前端拿它当提示文案
     */
    public record ToolInfo(String name,
                           String label,
                           String description,
                           String impl,
                           boolean defaultEnabled,
                           boolean available,
                           String unavailableReason) {

        /** 正常的工具(可用)—— 老的 5 个参数的构造方式 */
        public ToolInfo(String name, String label, String description, String impl, boolean defaultEnabled) {
            this(name, label, description, impl, defaultEnabled, true, null);
        }
    }

    /**
     * 工具清单 —— 给 {@code GET /v2/ai/tools} 用(前端拿它做工具开关)。
     *
     * <p>⚠️ {@code defaultEnabled} 要如实标:前端据此预先勾选,否则勾选状态和实际生效的工具对不上。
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
        // ⚠️ 「连上了但不能用」的分组也要列出来(标记成不可用):
        //    按钮凭空消失的话,用户只会以为功能坏了 —— 灰着 + 写清原因,他才知道该配什么。
        mcpGroups.skipped().forEach((name, reason) -> out.add(new ToolInfo(
                name,
                props.getMcpLabels().getOrDefault(name, name),
                reason,
                "MCP(" + name + ")",
                false,
                false,
                reason)));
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
