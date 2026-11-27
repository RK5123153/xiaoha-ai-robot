package com.quanxiaoha.xiaohaairobot.tools;

import com.quanxiaoha.xiaohaairobot.config.McpProperties;
import com.quanxiaoha.xiaohaairobot.config.ToolProperties;
import io.modelcontextprotocol.client.McpSyncClient;
import io.modelcontextprotocol.spec.McpSchema;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.ai.mcp.DefaultMcpToolNamePrefixGenerator;
import org.springframework.ai.mcp.McpToolNamePrefixGenerator;
import org.springframework.ai.mcp.SyncMcpToolCallbackProvider;
import org.springframework.ai.chat.model.ToolContext;
import org.springframework.ai.tool.ToolCallback;
import org.springframework.ai.tool.ToolCallbackProvider;
import org.springframework.ai.tool.definition.ToolDefinition;
import org.springframework.ai.tool.metadata.ToolMetadata;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.function.Supplier;

/**
 * MCP 服务器分组 —— 一个 MCP Server = 一组工具;分组名 = MCP 连接名(配置里的 {@code connections.<名字>})。
 *
 * <p>中文标签走 {@code app.tools.mcp-labels}(没配就用连接名兜底);也支持 {@code ?tools=getQQInfo} 精确点名单个工具。
 */
@Component
public class McpToolGroups {

    private static final Logger log = LoggerFactory.getLogger(McpToolGroups.class);

    /**
     * 跑 MCP 工具调用的线程池。
     *
     * <p>⚠️ 为什么要单独一个线程:工具调用是<b>阻塞</b>的(等上游响应),
     *    而「单次超时」必须由**我们**来判 —— 放到线程里 + {@code Future.get(超时)},
     *    超时就能立刻把模型放走,而不是陪着上游一起等。
     *
     * <p>⚠️ 线程必须是 daemon:应用停的时候不能等这些线程(它们可能正卡在上游)。
     */
    private static final ExecutorService CALL_EXECUTOR = Executors.newCachedThreadPool(r -> {
        Thread thread = new Thread(r, "mcp-tool-call");
        thread.setDaemon(true);
        return thread;
    });

    /**
     * 一组工具(来自同一个 MCP Server)。
     *
     * @param name       分组短名(= MCP 连接名),{@code ?tools=} 里用它
     * @param label      中文标签(前端按钮上显示)
     * @param serverName MCP Server 自报的名字(排查问题时对着日志看)
     * @param toolNames  该服务器提供的工具名
     * @param provider   工具提供者(把它交给 ChatClient,这一组工具就都发给模型)
     */
    public record Group(String name,
                        String label,
                        String serverName,
                        List<String> toolNames,
                        ToolCallbackProvider provider) {
    }

    /** key = 分组短名(= MCP 连接名) */
    private final Map<String, Group> groups = new LinkedHashMap<>();

    /** key = 单个工具名 → 它属于哪个组(支持 {@code ?tools=getQQInfo} 这种精确点名) */
    private final Map<String, Group> toolOwner = new LinkedHashMap<>();

    /** key = 单个工具名 → 工具本身 */
    private final Map<String, ToolCallback> toolCallbacks = new LinkedHashMap<>();

    /**
     * key = 分组短名 → 不可用的原因。
     *
     * <p>「连上了但不能用」的分组(比如官方 GitHub MCP Server 没配 PAT)——
     * 工具不发给模型,但要告诉前端「为什么这个分组是灰的」,
     * 否则按钮凭空消失,用户只会以为功能坏了。
     */
    private final Map<String, String> skipped = new LinkedHashMap<>();

    /**
     * Spring 用的构造器。
     *
     * <p>⚠️ 必须显式标 {@code @Autowired}:本类还有三个包内构造器(给单测用),
     * 多个构造器并存时 Spring 不知道该用哪个,会去找默认构造器然后失败。
     */
    @Autowired
    public McpToolGroups(ObjectProvider<List<McpSyncClient>> clients,
                         ObjectProvider<McpToolNamePrefixGenerator> nameGenerator,
                         ToolProperties props,
                         ToolResultGuard imageUrlGuard,
                         McpProperties mcpProps) {
        this(clients.getIfAvailable(), nameGenerator.getIfAvailable(), props, imageUrlGuard, mcpProps);
    }

    /**
     * 包内构造:直接给定分组(给单测用 —— 不起 MCP 服务也能测「按分组解析」)。
     */
    McpToolGroups(Map<String, Group> preset) {
        this.groups.putAll(preset);
        preset.values().forEach(group -> group.toolNames().forEach(n -> toolOwner.put(n, group)));
    }

    /**
     * 包内构造:给定分组 + 「连上了但不能用」的分组(给单测用)。
     *
     * @param preset  可用的分组
     * @param skipped 不可用的分组(名字 → 原因)
     */
    McpToolGroups(Map<String, Group> preset, Map<String, String> skipped) {
        this(preset);
        this.skipped.putAll(skipped);
    }

    /**
     * 真正的构造逻辑(测试里可以直接传 clients 列表)。
     *
     * @param clients   已连接上的 MCP 客户端(每个对应一个 MCP Server)
     * @param generator 工具名生成器(共享同一个,见下面 ⚠️)
     * @param props     配置(取 MCP 服务器的中文标签)
     */
    McpToolGroups(List<McpSyncClient> clients, McpToolNamePrefixGenerator generator, ToolProperties props,
                  ToolResultGuard imageUrlGuard, McpProperties mcpProps) {
        if (clients == null || clients.isEmpty()) {
            log.info("[mcp] 没有连上的 MCP Server(工具清单里不会有 mcp 分组)");
            return;
        }
        // ⚠️ 必须用**共享**的命名生成器:两个 Server 有同名工具时会给后一个加 alt_1_ 前缀,
        //    否则 Spring AI 见到同名工具会直接抛 "Multiple tools with the same name"。
        McpToolNamePrefixGenerator gen = (generator != null) ? generator : new DefaultMcpToolNamePrefixGenerator();

        for (McpSyncClient client : clients) {
            String connName = connectionNameOf(client);
            // ⚠️ ⚠️ 依赖 PAT 的连接,没 PAT 就**不把这一组工具给模型** ——
            //    官方 GitHub MCP Server 没有 PAT 时会走 OAuth 浏览器登录:
            //    模型一调 GitHub 工具就弹浏览器,把用户正在看的窗口抢走;
            //    而且那个 token 只存在内存里,服务重启后必再弹一次。
            //    与其让模型这么干,不如一开始就不把这组工具挂上 ——
            //    模型看不到 GitHub 工具,自然不会去调它,浏览器也就不会弹。
            //    (之前只 WARN 一句然后照挂,结果就是模型一调就弹 —— 白警告。)
            if (mcpProps != null && mcpProps.requiresPat(connName) && isBlank(mcpProps.getGithubPat())) {
                String reason = "没配 GITHUB_PERSONAL_ACCESS_TOKEN —— 官方 GitHub MCP Server 会走 OAuth 浏览器登录,"
                        + "模型一调工具就弹浏览器打断聊天。配一个 read-only 的 PAT 即可:"
                        + "https://github.com/settings/personal-access-tokens/new";
                skipped.put(connName, reason);
                log.warn("[mcp] MCP Server '{}' {},已跳过这一组工具(前端会把它显示成灰色并说明原因)", connName, reason);
                continue;
            }
            // ⚠️ 整个「连接 + 建工具组」都包在 try 里:某一个 MCP Server 连不上,
            //    只跳过它自己这一组工具,不能把整个应用拖死 ——
            //    QQ 头像这种辅助服务挂了,AI 对话本身照常用。
            //    前提:spring.ai.mcp.client.initialized=false(否则 Spring AI 在自动装配里
            //    就 initialize() 了,一个连不上 → 整个 List<McpSyncClient> bean 创建失败 → 应用起不来)。
            try {
                // 连接放在这里自己做(默认配置下 Spring AI 已经连过了,这里不会重复连)
                if (!client.isInitialized()) {
                    client.initialize();
                }

                // ⚠️ 黑名单在这里生效:被挡掉的工具根本不会发给模型。
                List<String> deny = props.getMcpToolDeny().getOrDefault(connName, List.of());
                SyncMcpToolCallbackProvider provider = SyncMcpToolCallbackProvider.builder()
                        .mcpClients(List.of(client))
                        .toolNamePrefixGenerator(gen)
                        .toolFilter((c, tool) -> !isDenied(tool.name(), deny))
                        .build();

                // ⚠️ 给每个工具套一层「图片地址体检」:上游改了规则图片地址就会失效
                //    (QQ 头像的 headimg_d 地址已废弃,一律 400),模型拿到失效地址会渲染出破图。
                //    同一层还套「单次调用超时」—— 按分组给(见 callTimeoutOf)。
                long callTimeoutMillis = callTimeoutOf(connName, props);
                List<String> names = new ArrayList<>();
                List<ToolCallback> wrapped = new ArrayList<>();
                for (ToolCallback callback : provider.getToolCallbacks()) {
                    ToolCallback safe = withToolResultGuard(callback, imageUrlGuard, callTimeoutMillis);
                    String toolName = safe.getToolDefinition().name();
                    names.add(toolName);
                    wrapped.add(safe);
                    toolCallbacks.put(toolName, safe);
                }

                String label = props.getMcpLabels().getOrDefault(connName, connName);
                String serverName = serverNameOf(client);
                ToolCallbackProvider safeProvider = () -> wrapped.toArray(new ToolCallback[0]);
                Group group = new Group(connName, label, serverName, List.copyOf(names), safeProvider);
                groups.put(connName, group);
                names.forEach(n -> toolOwner.put(n, group));

                log.info("[mcp] MCP Server '{}'({}) 已连接,{} 个工具: {}", connName, serverName, names.size(), names);
                if (!deny.isEmpty()) {
                    log.info("[mcp] '{}' 已屏蔽 {} 类工具(前缀:{})", connName, deny.size(), String.join(", ", deny));
                }
            } catch (Exception e) {
                // 这个 Server 不可用 → 只跳过它这一组,其余分组照常
                log.warn("[mcp] MCP Server '{}' 不可用,已跳过这一组工具: {}", connName, e.getMessage());
                log.debug("[mcp] MCP Server '{}' 失败详情", connName, e);
            }
        }
    }

    /**
     * 给工具回调套三层:「单次超时」+「图片地址体检」+「调用次数预算」。
     *
     * <p>预算用完时不再真的调工具,回一句「别再调了,直接作答」—— 模型连着报错会不停换参数重试
     * (见 {@link ToolCallBudget})。
     *
     * <p>⚠️ 超时这一层是<b>必须有</b>的:工具调用是阻塞的,上游挂起时它会一直等到
     *    SDK 自己的全局超时才返回。那段时间后端一个字节都不往 SSE 发,
     *    用户那边看着就是「页面卡死了」(实测:高德天气挂一次 = 100 秒静默)。
     *
     * @param callback       原始工具回调
     * @param guard          图片地址体检(可为 null)
     * @param timeoutMillis  单次调用超时(毫秒);<=0 = 不限制
     */
    private static ToolCallback withToolResultGuard(ToolCallback callback, ToolResultGuard guard,
                                                     long timeoutMillis) {
        final String toolName = callback.getToolDefinition().name();
        return new ToolCallback() {
            @Override
            public ToolDefinition getToolDefinition() {
                return callback.getToolDefinition();
            }

            @Override
            public ToolMetadata getToolMetadata() {
                return callback.getToolMetadata();
            }

            @Override
            public String call(String toolInput) {
                return repair(guard, callWithTimeout(toolName, timeoutMillis, () -> callback.call(toolInput)));
            }

            @Override
            public String call(String toolInput, ToolContext toolContext) {
                Object budget = (toolContext != null) ? toolContext.getContext().get(ToolCallBudget.CONTEXT_KEY) : null;
                if (!ToolCallBudget.tryConsume(budget)) {
                    log.warn("[mcp] 工具 '{}' 的调用次数已达上限,不再执行,让模型用已有信息作答",
                            toolName);
                    return "已达到本次请求的工具调用上限,请不要再调用工具,"
                            + "直接根据已有的信息回答;如果信息不足,就如实说明暂时查不到。";
                }
                return repair(guard, callWithTimeout(toolName, timeoutMillis,
                        () -> callback.call(toolInput, toolContext)));
            }
        };
    }

    /** 体检(没有体检器就原样返回) */
    private static String repair(ToolResultGuard guard, String raw) {
        return (guard == null) ? raw : guard.repair(raw);
    }

    /**
     * 给一次工具调用套上「单次超时」。
     *
     * <p>⚠️ 为什么不能光靠 SDK 自己的全局超时:那是<b>一个值管所有</b> MCP Server 的 ——
     *    为了 GitHub(偶尔跑到 60 秒以上)给宽了,天气这种 1~3 秒就回的接口
     *    一旦碰上上游挂起,就是一次一百秒的静默等待。
     *
     * @param toolName      工具名(给模型看的提示里要用)
     * @param timeoutMillis 超时(毫秒);<=0 = 不限制
     * @param call          真正的调用
     * @return 工具返回的文本;超时时返回一句「别再试了,直接作答」的话给模型
     */
    static String callWithTimeout(String toolName, long timeoutMillis, Supplier<String> call) {
        if (timeoutMillis <= 0) {
            return call.get();
        }
        Future<String> future = CALL_EXECUTOR.submit(call::get);
        try {
            return future.get(timeoutMillis, TimeUnit.MILLISECONDS);
        }
        catch (TimeoutException e) {
            // ⚠️ 要中断:不中断的话这个线程会一直挂到 SDK 自己的超时才退出,白占一个线程。
            //    SDK 的 callTool 是响应式 block(),可中断;它也不串行化并发调用,中断不影响别的调用。
            future.cancel(true);
            log.warn("[mcp] 工具 '{}' 调用超过 {} ms,已中断(上游多半挂了)", toolName, timeoutMillis);
            return "工具「" + toolName + "」调用超时(" + (timeoutMillis / 1000) + " 秒),上游服务没有响应。"
                    + "请不要再调用这个工具,直接根据已有的信息回答;如果信息不足,就如实说明暂时查不到。";
        }
        catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return "工具「" + toolName + "」调用被中断。";
        }
        catch (ExecutionException e) {
            // ⚠️ 工具本身报错(上游 500 / 参数不对)→ 原样抛出去,
            //    跟以前一样让 Spring AI 把异常变成「给模型的工具错误」。
            Throwable cause = e.getCause();
            if (cause instanceof RuntimeException re) {
                throw re;
            }
            throw new IllegalStateException("工具「" + toolName + "」调用失败:" + cause, cause);
        }
    }

    /**
     * 这个分组单次工具调用的超时(毫秒)。
     *
     * @param connName MCP 连接名(= 分组名)
     * @param props    工具配置
     * @return 超时毫秒;0 = 不限制
     */
    private static long callTimeoutOf(String connName, ToolProperties props) {
        if (props == null) {
            return 0;
        }
        Integer configured = props.getMcpCallTimeoutMillis().get(connName);
        if (configured != null) {
            return configured;
        }
        return props.getDefaultMcpCallTimeoutMillis();
    }

    private static boolean isBlank(String s) {
        return s == null || s.isBlank();
    }

    /** 工具名命中黑名单前缀了吗 */
    private static boolean isDenied(String toolName, List<String> denyPrefixes) {
        for (String prefix : denyPrefixes) {
            if (prefix != null && !prefix.isBlank() && toolName.startsWith(prefix.trim())) {
                return true;
            }
        }
        return false;
    }

    /** 所有分组(短名 → 组) */
    public Map<String, Group> groups() {
        return Collections.unmodifiableMap(groups);
    }

    /** 所有分组短名 */
    public List<String> groupNames() {
        return List.copyOf(groups.keySet());
    }

    /**
     * 「连上了但不能用」的分组 —— 分组名 → 不可用的原因。
     *
     * <p>给工具清单接口用:把这些分组也列出去(标记成不可用),
     * 前端就能把它们显示成灰色并说明原因,而不是让按钮凭空消失。
     */
    public Map<String, String> skipped() {
        return Collections.unmodifiableMap(skipped);
    }

    /** 按短名取分组;没有返回 null */
    public Group group(String name) {
        return groups.get(name);
    }

    /** 精确点名一个 MCP 工具;不属于任何分组返回 null */
    public ToolCallback toolCallback(String toolName) {
        return toolCallbacks.get(toolName);
    }

    /** 所有单个 MCP 工具的名字(不含分组名) */
    public List<String> knownToolNames() {
        return List.copyOf(toolCallbacks.keySet());
    }

    /**
     * 这个 MCP 客户端对应哪个连接。
     *
     * <p>Spring AI 建客户端时把连接名放进 {@code clientInfo.title},取 title 最准;没填时从 name 里截「xxx - 连接名」兜底。
     */
    private static String connectionNameOf(McpSyncClient client) {
        McpSchema.Implementation info = client.getClientInfo();
        if (info != null && info.title() != null && !info.title().isBlank()) {
            return info.title();
        }
        String name = (info != null && info.name() != null) ? info.name() : "";
        int idx = name.lastIndexOf(" - ");
        return idx >= 0 ? name.substring(idx + 3) : name;
    }

    /** MCP Server 自报的名字(排查时对着日志看) */
    private static String serverNameOf(McpSyncClient client) {
        McpSchema.Implementation info = client.getServerInfo();
        return (info != null && info.name() != null) ? info.name() : "未知";
    }
}
