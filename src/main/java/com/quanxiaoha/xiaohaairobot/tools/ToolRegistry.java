package com.quanxiaoha.xiaohaairobot.tools;

import com.quanxiaoha.xiaohaairobot.config.ToolProperties;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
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

    /**
     * Spring 会把所有 {@link AiTool} bean 收集成 List 注入进来 —— 加工具不用改本类。
     */
    public ToolRegistry(List<AiTool> toolBeans, ToolProperties props) {
        this.props = props;
        for (AiTool tool : toolBeans) {
            AiTool old = tools.put(tool.toolName(), tool);
            if (old != null) {
                // 两个工具同名 → 后注册的会把先注册的顶掉,模型只会看到一个,很难查
                throw new IllegalStateException("工具名重复:" + tool.toolName()
                        + "(" + old.getClass().getSimpleName() + " 与 " + tool.getClass().getSimpleName() + ")");
            }
        }
        log.info("[tool-registry] 已注册 {} 个工具: {};默认开启: {}",
                tools.size(), tools.keySet(), props.getDefaultTools());
    }

    /**
     * 解析 {@code ?tools=} 参数,返回要交给模型的工具对象列表。
     *
     * <p>支持:
     * <ul>
     *   <li>{@code datetime} —— 只要日期时间工具</li>
     *   <li>{@code datetime,weather} —— 两个都要(逗号分隔,空格会被忽略)</li>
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
                continue;
            }
            if (NONE.equals(name)) {
                picked.clear();
                continue;
            }
            if (!tools.containsKey(name)) {
                throw new IllegalArgumentException("未知的工具名:" + name
                        + ",可用工具:" + String.join(", ", tools.keySet()));
            }
            picked.add(name);
        }
        // 按「注册顺序」输出,保证同一组工具发给模型时的顺序是稳定的
        return tools.values().stream()
                .filter(t -> picked.contains(t.toolName()))
                .map(t -> (Object) t)
                .toList();
    }

    /**
     * 工具清单 —— 给 {@code GET /v2/ai/tools} 用。
     *
     * @return 每个工具一条:短名 / 说明 / 实现类
     */
    public List<Map<String, String>> describe() {
        List<Map<String, String>> out = new ArrayList<>(tools.size());
        tools.forEach((name, tool) -> {
            Map<String, String> item = new LinkedHashMap<>();
            item.put("name", name);
            item.put("description", tool.toolDescription());
            item.put("impl", tool.getClass().getSimpleName());
            out.add(item);
        });
        return out;
    }

    /** 已注册的工具数量 */
    public int size() {
        return tools.size();
    }
}
