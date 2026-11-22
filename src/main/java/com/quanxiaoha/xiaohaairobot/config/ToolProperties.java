package com.quanxiaoha.xiaohaairobot.config;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 工具调用(Tool Calling)的默认配置 —— 对应 {@code app.tools.*}。
 *
 * <p><b>为什么要「默认开启」</b>:模型的知识有截止日期,它<b>不知道「现在」是哪天</b>。
 * 不给工具的话,用户问「今天是几号」只能得到一句「我无法读取实时日期」——
 * 这正是聊天界面里最常见的无厘头回答。
 *
 * <p>所以把「取当前时间」这种零成本、几乎不会误触发的工具设为默认开启:
 * 每次请求多带几百 token,换来「今天几号」「现在几点」这类问题能直接答对。
 *
 * <p>调用方仍然可以用 {@code ?tools=} 覆盖:{@code ?tools=weather} 只开天气,
 * {@code ?tools=none} 一个都不开(见 {@link com.quanxiaoha.xiaohaairobot.tools.ToolRegistry})。
 */
@Component
@ConfigurationProperties(prefix = "app.tools")
public class ToolProperties {

    /**
     * 请求<b>没带</b> {@code ?tools=} 时默认开启哪些工具(短名,见 {@code GET /v2/ai/tools})。
     *
     * <p>默认只开 {@code datetime}(取当前日期时间):零成本、不调任何外部服务。
     * {@code weather} 会真的发 HTTP 请求查天气,要不要默认开由使用者决定 ——
     * 想开就在这里加一行(或者让前端传 {@code ?tools=weather})。
     *
     * <p>置成空列表 = 默认一个工具都不开(回到「纯聊天」)。
     */
    private List<String> defaultTools = new ArrayList<>(List.of("datetime"));

    /**
     * MCP 服务器的中文标签 —— key 是 <b>MCP 连接名</b>
     * (即 {@code spring.ai.mcp.client.*.connections.<名字>} 里的那个名字),
     * value 是前端按钮上显示的文字。
     *
     * <p>例:{@code amap: 高德地图} → 前端显示「高德地图」,请求时用 {@code ?tools=amap}。
     * 没配的连接用连接名兜底(不会报错)。
     */
    private Map<String, String> mcpLabels = new LinkedHashMap<>();

    /**
     * MCP 工具黑名单 —— key = MCP 连接名,value = <b>工具名前缀</b>列表。
     *
     * <p>命中的工具<b>不会发给模型</b>(服务端那边照样有,只是我们不暴露)。
     *
     * <p>为什么需要它:
     * <ul>
     *   <li><b>提示词体积</b>:GitHub 那个服务器有 26 个工具,每个都带一份完整 JSON Schema,
     *       全给模型要多花几千 token,首 token 也慢(实测一个请求 177 秒)。</li>
     *   <li><b>安全</b>:里面混着 {@code create_or_update_file} / {@code push_files} /
     *       {@code merge_pull_request} 这类**会改仓库**的工具。配了 PAT 之后,
     *       模型可能真的去推代码、建 issue —— 那不该是「问一句」的默认能力。</li>
     * </ul>
     * 所以默认只暴露只读工具(搜索/读取/列目录),要写操作就把黑名单去掉。
     *
     * <p>例:{@code github: [create_, update_, push_, merge_, fork_, add_]}
     */
    private Map<String, List<String>> mcpToolDeny = new LinkedHashMap<>();

    /**
     * 一次请求里最多允许几次工具调用(所有 MCP 工具加起来)。
     *
     * <p>工具开始报错时(上游限流、接口挂了),模型往往不会停,会换个参数接着试 ——
     * 每次调用都等上游超时,一个请求能拖好几分钟,最后把 SSE 的总时限耗光。
     * 这个上限就是那个闸门:用满之后不再执行工具,回一句「别再调了,直接作答」。
     *
     * <p>设成 0 = 不限制。
     */
    private int maxCallsPerRequest = 8;

    /**
     * 一次请求里,工具调用的总时限(毫秒)。
     *
     * <p>为什么还要时间这一道:次数管不住「一次调用就挂很久」的情况 ——
     * 比如官方 GitHub MCP Server 没配 PAT 时会去做 OAuth 设备码认证,
     * 那一步连不上 github.com 就会一直挂着,一次调用就把整个请求的时间吃掉。
     * 超时之后不再发起新的工具调用,让模型拿已有信息收尾。
     *
     * <p>0 = 不限制。
     */
    private int maxToolCallMillis = 60000;

    /**
     * 工具返回的数组最多保留几个元素。
     *
     * <p>⚠️ 为什么必须限制:工具一次可能返回**巨量**数据。
     * 实测 GitHub 搜 20 个仓库 = 134 KB ≈ 3.3 万 token ——
     * 模型的上下文被它撑爆后,单次调用就要 2 分钟,一个请求能拖到 5 分钟超时。
     * 而模型真正需要的往往只是前几个结果。
     *
     * <p>0 = 不限制。
     */
    private int maxResultItems = 5;

    /**
     * 工具返回的单个字符串最多保留多少字符(兜底,针对非 JSON 的大段文本)。
     *
     * <p>0 = 不限制。
     */
    private int maxResultChars = 20000;

    public List<String> getDefaultTools() {
        return defaultTools;
    }

    public void setDefaultTools(List<String> defaultTools) {
        this.defaultTools = defaultTools;
    }

    public Map<String, String> getMcpLabels() {
        return mcpLabels;
    }

    public void setMcpLabels(Map<String, String> mcpLabels) {
        this.mcpLabels = mcpLabels;
    }

    public Map<String, List<String>> getMcpToolDeny() {
        return mcpToolDeny;
    }

    public void setMcpToolDeny(Map<String, List<String>> mcpToolDeny) {
        this.mcpToolDeny = mcpToolDeny;
    }

    public int getMaxCallsPerRequest() {
        return maxCallsPerRequest;
    }

    public void setMaxCallsPerRequest(int maxCallsPerRequest) {
        this.maxCallsPerRequest = maxCallsPerRequest;
    }

    public int getMaxToolCallMillis() {
        return maxToolCallMillis;
    }

    public void setMaxToolCallMillis(int maxToolCallMillis) {
        this.maxToolCallMillis = maxToolCallMillis;
    }

    public int getMaxResultItems() {
        return maxResultItems;
    }

    public void setMaxResultItems(int maxResultItems) {
        this.maxResultItems = maxResultItems;
    }

    public int getMaxResultChars() {
        return maxResultChars;
    }

    public void setMaxResultChars(int maxResultChars) {
        this.maxResultChars = maxResultChars;
    }
}
