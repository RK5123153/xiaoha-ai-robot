package com.quanxiaoha.xiaohaairobot.tools;

import com.quanxiaoha.xiaohaairobot.config.ToolProperties;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.ai.mcp.SyncMcpToolCallbackProvider;
import org.springframework.ai.tool.ToolCallback;
import org.springframework.ai.tool.ToolCallbackProvider;
import org.springframework.beans.factory.ObjectProvider;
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
 * <p><b>MCP 工具</b>(高德地图)比较特殊:它们不是本项目的类,而是 MCP Server 那边
 * 声明的(天气、IP 定位、周边搜索……),由 Spring AI 装配成
 * {@link SyncMcpToolCallbackProvider} 这个 {@link ToolCallbackProvider} bean。
 * 这里把它当成一个整体登记成 {@value #MCP_TOOL_NAME} —— {@code ?tools=amap}
 * 就等于「把高德那 9 个工具全给模型」。
 */
@Component
public class ToolRegistry {

    private static final Logger log = LoggerFactory.getLogger(ToolRegistry.class);

    /** 显式关闭本次请求的全部工具 */
    private static final String NONE = "none";

    /** MCP 工具在 {@code ?tools=} 里的名字 —— 对应高德地图 MCP Server */
    public static final String MCP_TOOL_NAME = "amap";

    /** key = 工具短名,value = 工具实例。LinkedHashMap 保留注册顺序,清单输出更稳定 */
    private final Map<String, AiTool> tools = new LinkedHashMap<>();

    /** 默认开哪些工具(app.tools.default-tools) */
    private final ToolProperties props;

    /** MCP 工具提供者;MCP 客户端没启用时为 null */
    private final ToolCallbackProvider mcpTools;

    /** MCP 提供的工具名(给工具清单用) */
    private final List<String> mcpToolNames = new ArrayList<>();

    /**
     * Spring 会把所有 {@link AiTool} bean 收集成 List 注入进来 —— 加工具不用改本类。
     *
     * @param toolBeans         本地工具
     * @param props             默认工具配置
     * @param mcpToolProviders  MCP 工具提供者(用 ObjectProvider:MCP 客户端关着时压根没这个 bean)
     */
    public ToolRegistry(List<AiTool> toolBeans, ToolProperties props,
                        ObjectProvider<SyncMcpToolCallbackProvider> mcpToolProviders) {
        this.props = props;
        this.mcpTools = mcpToolProviders.getIfAvailable();

        for (AiTool tool : toolBeans) {
            AiTool old = tools.put(tool.toolName(), tool);
            if (old != null) {
                // 两个工具同名 → 后注册的会把先注册的顶掉,模型只会看到一个,很难查
                throw new IllegalStateException("工具名重复:" + tool.toolName()
                        + "(" + old.getClass().getSimpleName() + " 与 " + tool.getClass().getSimpleName() + ")");
            }
        }

        if (mcpTools != null) {
            collectMcpToolNames();
            log.info("[tool-registry] MCP 工具已就绪({}): {}", MCP_TOOL_NAME, mcpToolNames);
        }

        log.info("[tool-registry] 已注册 {} 个本地工具: {};默认开启: {}",
                tools.size(), tools.keySet(), props.getDefaultTools());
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
            return resolveNames(props.getDefaultTools());
        }
        if (NONE.equalsIgnoreCase(spec.trim())) {
            return List.of();
        }
        return resolveNames(List.of(spec.split(",")));
    }

    /**
     * 按名字列表挑工具。
     *
     * <p>用 Set 收集「要开哪些工具」,天然去重:
     * ⚠️ 同一个工具注册两次会被 Spring AI 直接拒绝
     *    (ToolCallingChatOptions.validateToolCallbacks → "Multiple tools with the same name"),
     *    所以 "datetime,all" 这种写法必须在这里就折叠掉。
     */
    private List<Object> resolveNames(List<String> names) {
        Set<String> picked = new LinkedHashSet<>();
        for (String raw : names) {
            if (raw == null) {
                continue;
            }
            String name = raw.trim().toLowerCase(Locale.ROOT);
            if (name.isEmpty()) {
                continue;
            }
            if ("all".equals(name)) {
                picked.addAll(tools.keySet());
                // ⚠️ MCP 没连上时不能把 MCP 加进来 ——
                //    否则最后会把一个 null 的 provider 塞给 ChatClient.tools(...)
                if (mcpTools != null) {
                    picked.add(MCP_TOOL_NAME);
                }
                continue;
            }
            if (NONE.equals(name)) {
                picked.clear();
                continue;
            }
            if (MCP_TOOL_NAME.equals(name)) {
                if (mcpTools == null) {
                    throw new IllegalArgumentException("MCP 工具不可用:高德地图 MCP Server 没连上"
                            + "(检查 spring.ai.mcp.client.enabled、AMAP_MAPS_API_KEY,以及机器上有没有 Node.js)");
                }
                picked.add(MCP_TOOL_NAME);
                continue;
            }
            if (!tools.containsKey(name)) {
                throw new IllegalArgumentException("未知的工具名:" + name
                        + ",可用工具:" + String.join(", ", availableNames()));
            }
            picked.add(name);
        }

        // 按「注册顺序」输出,保证同一组工具发给模型时的顺序是稳定的
        List<Object> resolved = new ArrayList<>();
        tools.values().stream()
                .filter(t -> picked.contains(t.toolName()))
                .forEach(resolved::add);
        if (picked.contains(MCP_TOOL_NAME)) {
            // MCP 工具作为一个整体交给模型 —— 它自己内部是 9 个高德工具
            resolved.add(mcpTools);
        }
        return resolved;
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
        List<ToolInfo> out = new ArrayList<>(tools.size() + 1);
        tools.forEach((name, tool) -> out.add(new ToolInfo(
                name,
                tool.toolLabel(),
                tool.toolDescription(),
                tool.getClass().getSimpleName(),
                defaults.contains(name))));
        if (mcpTools != null) {
            out.add(new ToolInfo(
                    MCP_TOOL_NAME,
                    "高德地图",
                    "高德地图 MCP Server 提供的工具:" + String.join(", ", mcpToolNames),
                    "MCP(高德地图)",
                    defaults.contains(MCP_TOOL_NAME)));
        }
        return out;
    }

    /** 已注册的工具数量(本地工具,不含 MCP) */
    public int size() {
        return tools.size();
    }

    /** 所有可用的工具名(报错时列给调用方看) */
    private List<String> availableNames() {
        List<String> names = new ArrayList<>(tools.keySet());
        if (mcpTools != null) {
            names.add(MCP_TOOL_NAME);
        }
        return names;
    }

    /**
     * 把 MCP Server 提供的工具名抓出来(只为日志和清单用)。
     *
     * <p>拿不到不算错误:MCP 客户端连不上时 Spring 早就启动失败了,这里只是兜底。
     */
    private void collectMcpToolNames() {
        try {
            for (ToolCallback callback : mcpTools.getToolCallbacks()) {
                mcpToolNames.add(callback.getToolDefinition().name());
            }
        }
        catch (RuntimeException e) {
            log.warn("[tool-registry] 读取 MCP 工具清单失败: {}", e.getMessage());
        }
    }
}
