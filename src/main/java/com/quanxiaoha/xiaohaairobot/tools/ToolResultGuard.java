package com.quanxiaoha.xiaohaairobot.tools;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.quanxiaoha.xiaohaairobot.config.ToolProperties;
import com.quanxiaoha.xiaohaairobot.support.JsonSupport;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.Collection;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executor;
import java.util.concurrent.TimeUnit;
import java.util.function.Predicate;

/**
 * 工具结果的「体检 + 瘦身」—— 喂给模型之前先收拾一下。
 *
 * <p><b>两件事</b>:
 * <ol>
 *   <li><b>图片地址体检</b>:上游给的图片地址可能已经失效(见下面的说明)</li>
 *   <li><b>结果瘦身</b>:工具一次可能返回巨量数据,把模型的上下文撑爆</li>
 * </ol>
 *
 * <p><b>为什么需要它</b>:工具返回的数据来自第三方网站,而第三方随时可能改规则。
 * 实例:QQ 头像接口返回的 {@code https://q.qlogo.cn/headimg_d?dst_uin=…} 地址
 * <b>QQ 已经废弃了,现在一律 HTTP 400</b>(同一个结果里的另两个地址却还能用)。
 * 模型不知道哪个地址是坏的,它会挑第一个 —— 于是前端渲染出一个**破图**,
 * 而后端日志里「模型、工具、Markdown 全都正常」,特别难查。
 *
 * <p><b>怎么办</b>:在把工具结果交给模型**之前**探一遍这些地址:
 * <ul>
 *   <li>同一个 JSON 对象里的几个 URL 字段,通常是同一张图的<b>几个候选</b>
 *       (比如 {@code avatar_apiurl_1/2/3})</li>
 *   <li>只要还有<b>一个</b>能访问,就把访问不了的那些<b>换成能访问的那个</b>
 *       —— 模型挑哪个都是好图</li>
 *   <li>全都访问不了 → 原样返回(让模型如实告诉用户取不到图)</li>
 * </ul>
 *
 * <p><b>为什么放在后端而不是 MCP Server 里</b>:地址失效是<b>上游网站</b>的问题,
 * MCP Server 只是如实转发;后端是「把工具数据喂给模型」的那一环,
 * 在这里做一次兜底,谁都不用改 —— 换任何数据源都能受益。
 *
 * <p>⚠️ <b>只处理 http/https</b>:工具返回的地址会被真的发一次请求,
 * 别让它能指向本地文件之类的奇怪协议。
 */
@Component
public class ToolResultGuard {

    private static final Logger log = LoggerFactory.getLogger(ToolResultGuard.class);

    /**
     * 探测单个地址的超时。
     *
     * <p>⚠️ <b>不能给太短</b>:到国内 CDN 的**冷连接**(DNS + TCP + TLS)实测要 1~8 秒,
     * 超时给 2 秒会把「能用的地址」也判成死的(第一次探测必踩)。
     * 连接是复用的(第一次慢,之后走连接池很快),所以这个成本只付一次。
     */
    private static final Duration PROBE_TIMEOUT = Duration.ofSeconds(6);

    /** 探测结果的缓存时长(分钟)—— 同一个地址不用反复探 */
    private static final long PROBE_CACHE_MILLIS = 10 * 60 * 1000L;

    /** 嵌套 JSON 的最大处理层数(MCP 的返回值是双层 JSON) */
    private static final int MAX_DEPTH = 3;

    /**
     * 数组最多保留几个元素。
     *
     * <p>⚠️ 为什么必须瘦身:工具一次可能返回**巨量**数据。
     * 实测:GitHub 搜索 20 个仓库 = **134 KB ≈ 3.3 万 token** ——
     * 模型带上这个上下文再说话,单次调用就要 2 分钟,一个请求能拖到 5 分钟超时。
     * 而模型真正需要的往往只是前几个结果。
     *
     * <p>只裁数组、不动对象字段:数组里是「一批同类记录」,砍掉尾部是安全的;
     * 动对象字段有风险(可能把真正的数据删掉 —— 比如 QQ 接口的 data 字段)。
     */
    private int maxArrayItems = 5;

    /**
     * 单个字符串最多保留多少字符。
     *
     * <p>兜底:工具返回一大坨纯文本时(不是 JSON),按字符数砍一刀,
     * 并在末尾留个标记,让模型知道「后面被截掉了」。
     */
    private int maxStringChars = 20000;

    public void setMaxArrayItems(int maxArrayItems) {
        this.maxArrayItems = maxArrayItems;
    }

    public void setMaxStringChars(int maxStringChars) {
        this.maxStringChars = maxStringChars;
    }

    /**
     * 探测用的执行器:每个任务起一个虚拟线程。
     *
     * <p>⚠️ {@code ThreadFactory} <b>不是</b> {@code Executor} 的子类型,不能直接传给
     * {@code CompletableFuture.supplyAsync},得包一层。
     */
    private static final Executor PROBE_EXECUTOR = runnable -> {
        Thread thread = Thread.ofVirtual().name("image-probe-", 0).unstarted(runnable);
        thread.start();
    };

    /** 探测用的 HTTP 客户端(线程安全,复用连接池) */
    private static final HttpClient HTTP_CLIENT = HttpClient.newBuilder()
            .connectTimeout(PROBE_TIMEOUT)
            .followRedirects(HttpClient.Redirect.NORMAL)
            .build();

    /** 「这个地址还能不能访问」——抽成函数,单测里可以换成假的,不用真发 HTTP */
    private final Predicate<String> prober;

    /** 探测结果缓存:URL → (能不能访问, 什么时候探的) */
    private final Map<String, ProbeCache> probeCache = new ConcurrentHashMap<>();

    /** Spring 用的构造器:探测走真实 HTTP,瘦身阈值取配置 */
    @Autowired
    public ToolResultGuard(ToolProperties props) {
        this(ToolResultGuard::probeHttp);
        this.maxArrayItems = props.getMaxResultItems();
        this.maxStringChars = props.getMaxResultChars();
    }

    /** 包内构造:塞一个假探测器,单测不用联网 */
    ToolResultGuard(Predicate<String> prober) {
        this.prober = prober;
    }

    /**
     * 体检并修复工具结果里的失效图片地址。
     *
     * @param raw 工具返回的原始文本(通常是 JSON)
     * @return 修好的文本;没发现问题就原样返回
     */
    public String repair(String raw) {
        return repair(raw, 0);
    }

    /**
     * @param depth 递归深度 —— MCP 的返回值是<b>双层 JSON</b>
     *              ({@code [{"text":"{...}"}]}),图片地址藏在里层的字符串里,
     *              所以要能钻进字符串里继续解析;深度上限防止无限递归。
     */
    private String repair(String raw, int depth) {
        // ⚠️ 这里**不能**再用「没有 http 就直接返回」的短路:
        //    那是当初只做图片体检时的优化,现在还要做「结果瘦身」——
        //    跟有没有 URL 无关(工具返回一大坨纯文本同样要瘦身)。
        if (raw == null || raw.isBlank() || depth > MAX_DEPTH) {
            return raw;
        }
        JsonNode root;
        try {
            root = JsonSupport.mapper().readTree(raw);
        }
        catch (Exception e) {
            // 不是 JSON(工具返回的是纯文本)→ 没那么多结构可利用,原样返回
            return raw;
        }
        if (!root.isObject() && !root.isArray()) {
            return raw;
        }
        if (!repairNode(root, depth)) {
            return raw;
        }
        return JsonSupport.toJson(root);
    }

    /** 递归走 JSON 树,逐个对象处理 */
    private boolean repairNode(JsonNode node, int depth) {
        boolean changed = false;
        if (node instanceof ObjectNode obj) {
            changed |= repairObject(obj, depth);
            for (Map.Entry<String, JsonNode> entry : obj.properties()) {
                changed |= repairNode(entry.getValue(), depth);
            }
        }
        else if (node instanceof ArrayNode arr) {
            // 数组瘦身:只留前 N 个元素(尾部的记录模型多半用不上)
            if (arr.size() > maxArrayItems) {
                int before = arr.size();
                ArrayNode trimmed = arr.deepCopy();
                while (trimmed.size() > maxArrayItems) {
                    trimmed.remove(trimmed.size() - 1);
                }
                arr.removeAll();
                arr.addAll(trimmed);
                log.info("[tool-result] 数组太长,只保留前 {} 个(共 {} 个)", maxArrayItems, before);
                changed = true;
            }
            for (JsonNode child : arr) {
                changed |= repairNode(child, depth);
            }
        }
        return changed;
    }

    /**
     * 处理一个 JSON 对象:
     * <ol>
     *   <li>把里面「访问不了」的 URL 换成「能访问」的那个(同一组候选)</li>
     *   <li>字符串里如果还嵌着 JSON(比如 MCP 的双层编码),钻进去继续处理</li>
     * </ol>
     */
    private boolean repairObject(ObjectNode obj, int depth) {
        boolean changed = repairDeadUrls(obj);

        // 嵌套 JSON:MCP 的返回值长这样 [{"text":"{\"code\":200,...}"}] ——
        // 真正的数据在里层的字符串里,得钻进去才能看到那些图片地址
        for (Map.Entry<String, JsonNode> entry : obj.properties()) {
            JsonNode value = entry.getValue();
            if (!value.isTextual()) {
                continue;
            }
            String text = value.asText();
            String trimmed = text.stripLeading();
            if (!trimmed.startsWith("{") && !trimmed.startsWith("[")) {
                // 不是 JSON 的长文本 → 按字符数截断(末尾留个标记,让模型知道被截了)
                if (text.length() > maxStringChars) {
                    obj.put(entry.getKey(),
                            text.substring(0, maxStringChars) + "…(内容过长,已截断,共 " + text.length() + " 字符)");
                    changed = true;
                }
                continue;
            }
            String fixed = repair(text, depth + 1);
            if (!fixed.equals(text)) {
                obj.put(entry.getKey(), fixed);
                changed = true;
            }
        }
        return changed;
    }

    /**
     * 把同一个对象里「访问不了」的 URL 换成「能访问」的那个。
     *
     * <p>只处理<b>同一个对象里</b>的 URL —— 它们通常是一组候选(同一张图的几个尺寸/域名),
     * 互相替换是安全的。不同对象的 URL 不混用(那可能是不同的图)。
     */
    private boolean repairDeadUrls(ObjectNode obj) {
        Map<String, String> candidates = new LinkedHashMap<>();
        obj.properties().forEach(entry -> {
            JsonNode value = entry.getValue();
            if (value.isTextual() && isHttpUrl(value.asText())) {
                candidates.put(entry.getKey(), value.asText());
            }
        });
        // 只有一个候选就没得挑(替换自己没意思),直接跳过
        if (candidates.size() < 2) {
            return false;
        }

        Map<String, Boolean> alive = probeAll(candidates.values());
        String winner = candidates.values().stream()
                .filter(url -> Boolean.TRUE.equals(alive.get(url)))
                .findFirst()
                .orElse(null);
        if (winner == null) {
            // 一个都访问不了 → 保持原样,让模型如实告诉用户「取不到图」
            log.warn("[image-guard] 候选图片地址全都访问不了,保持原样: {}", candidates.values());
            return false;
        }

        boolean changed = false;
        for (Map.Entry<String, String> entry : candidates.entrySet()) {
            // ⚠️ 只换「访问不了」的 —— 还能用的保持原样(它们多半是不同尺寸的图,
            //    全换成同一个就把候选的语义抹掉了)
            if (!Boolean.TRUE.equals(alive.get(entry.getValue()))) {
                log.warn("[image-guard] 图片地址已失效,换成可用的那个: {} → {}",
                        entry.getValue(), winner);
                obj.put(entry.getKey(), winner);
                changed = true;
            }
        }
        return changed;
    }

    /**
     * 并发探测一批地址(用虚拟线程,几个 CDN 的往返时间重叠掉)。
     *
     * <p>结果<b>带缓存</b>:同一个地址 10 分钟内不重复探 —— 冷连接慢,不该每个请求都付一次。
     */
    private Map<String, Boolean> probeAll(Collection<String> urls) {
        Map<String, CompletableFuture<Boolean>> futures = new HashMap<>();
        for (String url : urls) {
            if (futures.containsKey(url)) {
                continue;
            }
            Boolean cached = cachedProbe(url);
            if (cached != null) {
                futures.put(url, CompletableFuture.completedFuture(cached));
                continue;
            }
            futures.put(url, CompletableFuture.<Boolean>supplyAsync(() -> {
                boolean alive = prober.test(url);
                cacheProbe(url, alive);
                return alive;
            }, PROBE_EXECUTOR));
        }
        Map<String, Boolean> result = new HashMap<>();
        futures.forEach((url, future) -> {
            try {
                result.put(url, future.get(PROBE_TIMEOUT.toSeconds() + 2, TimeUnit.SECONDS));
            }
            catch (Exception e) {
                // 探测本身失败(超时/异常)→ 认为不可用
                result.put(url, false);
            }
        });
        return result;
    }

    /** 读缓存:没缓存过返回 null */
    private Boolean cachedProbe(String url) {
        ProbeCache entry = probeCache.get(url);
        if (entry == null) {
            return null;
        }
        if (System.currentTimeMillis() - entry.at() > PROBE_CACHE_MILLIS) {
            probeCache.remove(url);
            return null;
        }
        return entry.alive();
    }

    /** 写缓存 */
    private void cacheProbe(String url, boolean alive) {
        probeCache.put(url, new ProbeCache(alive, System.currentTimeMillis()));
    }

    /** 缓存里的一条:能不能访问 + 探测时间 */
    private record ProbeCache(boolean alive, long at) {
    }

    /** 是不是 http/https 的地址 */
    private static boolean isHttpUrl(String value) {
        return value.startsWith("http://") || value.startsWith("https://");
    }

    /**
     * 探一个地址:HEAD 请求,能拿到 2xx/3xx 就算还活着。
     *
     * <p>用 HEAD 而不是 GET:只关心「在不在」,不用把几十 KB 的图下载下来。
     */
    private static boolean probeHttp(String url) {
        try {
            HttpRequest request = HttpRequest.newBuilder(URI.create(url))
                    .timeout(PROBE_TIMEOUT)
                    .method("HEAD", HttpRequest.BodyPublishers.noBody())
                    .build();
            HttpResponse<Void> response = HTTP_CLIENT.send(request, HttpResponse.BodyHandlers.discarding());
            int status = response.statusCode();
            return status >= 200 && status < 400;
        }
        catch (Exception e) {
            // 连不上 / 超时 / URL 非法 → 不可用
            return false;
        }
    }
}
