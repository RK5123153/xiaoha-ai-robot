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
 * <p>默认开零成本的 {@code datetime} 让模型能答「今天几号」;调用方可用 {@code ?tools=} 覆盖
 * ({@code ?tools=none} 全关,见 {@link com.quanxiaoha.xiaohaairobot.tools.ToolRegistry})。
 */
@Component
@ConfigurationProperties(prefix = "app.tools")
public class ToolProperties {

    /**
     * 请求<b>没带</b> {@code ?tools=} 时默认开启哪些工具(短名,见 {@code GET /v2/ai/tools});
     * 默认只开零成本、不调外部服务的 {@code datetime}。置成空列表 = 默认一个工具都不开。
     */
    private List<String> defaultTools = new ArrayList<>(List.of("datetime"));

    /**
     * MCP 服务器的中文标签 —— key 是 MCP 连接名({@code spring.ai.mcp.client.*.connections.<名字>}),
     * value 是前端按钮上显示的文字;没配的连接用连接名兜底(不会报错)。
     */
    private Map<String, String> mcpLabels = new LinkedHashMap<>();

    /**
     * MCP 工具黑名单 —— key = MCP 连接名,value = <b>工具名前缀</b>列表;命中的工具<b>不会发给模型</b>。
     * 用来压提示词体积(每个工具带一份完整 JSON Schema)和挡掉会改仓库的写操作
     * (如 {@code create_or_update_file} / {@code push_files})。
     */
    private Map<String, List<String>> mcpToolDeny = new LinkedHashMap<>();

    /**
     * 一次请求里最多允许几次工具调用(所有 MCP 工具加起来);用满后不再执行工具,让模型直接作答。
     * 上游限流/报错时模型往往不停换参数重试,这个上限用来兜住请求总时长。设成 0 = 不限制。
     */
    private int maxCallsPerRequest = 8;

    /**
     * 一次请求里工具调用的总时限(毫秒);超时后不再发起新调用,让模型拿已有信息收尾。
     * 次数管不住「一次调用就挂很久」的情况(如 MCP 服务做 OAuth 认证连不上)。0 = 不限制。
     */
    private int maxToolCallMillis = 60000;

    /**
     * 每个 MCP 分组<b>单次</b>工具调用的超时(毫秒);key = MCP 连接名(amap / qq / github)。
     *
     * <p>⚠️ 为什么按分组给,而不是全局一个值:
     * 各 MCP Server 的耗时差着数量级 —— 天气查询正常 1~3 秒,
     * 而 GitHub 匿名调用被限流时能跑 60 秒以上。
     * 用一个「最宽的值」当全局默认(以前就是 100 秒),快的那些一旦碰上上游挂起,
     * 就是一次<b>一百秒的静默等待</b>:那段时间后端一个字节都不往 SSE 发,
     * 用户那边看着就是「页面卡死了」。
     *
     * <p>0 = 不限制(慎用:一次调用就能把这轮请求拖到 SSE 总时限耗光)。
     */
    private Map<String, Integer> mcpCallTimeoutMillis = new LinkedHashMap<>();

    /**
     * {@link #mcpCallTimeoutMillis} 里没列出的分组用这个超时(毫秒);0 = 不限制。
     */
    private int defaultMcpCallTimeoutMillis = 20000;

    /**
     * 工具返回的数组最多保留几个元素;⚠️ 必须限制,一次返回可能几十 KB(约 3 万 token),会撑爆上下文。
     * 0 = 不限制。
     */
    private int maxResultItems = 5;

    /** 工具返回的单个字符串最多保留多少字符(兜底,针对非 JSON 的大段文本)。0 = 不限制。 */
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

    public Map<String, Integer> getMcpCallTimeoutMillis() {
        return mcpCallTimeoutMillis;
    }

    public void setMcpCallTimeoutMillis(Map<String, Integer> mcpCallTimeoutMillis) {
        this.mcpCallTimeoutMillis = mcpCallTimeoutMillis;
    }

    public int getDefaultMcpCallTimeoutMillis() {
        return defaultMcpCallTimeoutMillis;
    }

    public void setDefaultMcpCallTimeoutMillis(int defaultMcpCallTimeoutMillis) {
        this.defaultMcpCallTimeoutMillis = defaultMcpCallTimeoutMillis;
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
