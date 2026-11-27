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
 * 工具结果的「体检 + 瘦身」—— 喂给模型之前先收拾一下:把失效的图片地址换成还能用的,并把巨量结果裁小。
 *
 * <p>⚠️ 只处理 http/https:工具返回的地址会被真的发一次请求,别让它指向本地文件之类的奇怪协议。
 */
@Component
public class ToolResultGuard {

    private static final Logger log = LoggerFactory.getLogger(ToolResultGuard.class);

    /**
     * 探测单个地址的超时。
     *
     * <p>⚠️ 不能给太短:国内 CDN 冷连接(DNS + TCP + TLS)实测要 1~8 秒,这里取 6 秒做折中;给 2 秒会把「能用的地址」也判死。
     */
    private static final Duration PROBE_TIMEOUT = Duration.ofSeconds(6);

    /** 探测结果的缓存时长(毫秒,10 分钟)—— 同一个地址不用反复探 */
    private static final long PROBE_CACHE_MILLIS = 10 * 60 * 1000L;

    /** 嵌套 JSON 的最大处理层数(MCP 的返回值是双层 JSON) */
    private static final int MAX_DEPTH = 3;

    /**
     * 数组最多保留几个元素。
     *
     * <p>⚠️ 工具一次可能返回巨量数据(GitHub 搜 20 个仓库 ≈ 3.3 万 token),裁尾部即可;
     * 只裁数组、不动对象字段(动字段可能把真正的数据删掉)。
     */
    private int maxArrayItems = 5;

    /**
     * 单个字符串最多保留多少字符 —— 纯文本兜底,末尾留个标记让模型知道被截断了。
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
     * <p>⚠️ {@code ThreadFactory} 不是 {@code Executor} 的子类型,不能直接传给 {@code CompletableFuture.supplyAsync}。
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
     * @param depth 递归深度 —— MCP 返回值是双层 JSON({@code [{"text":"{...}"}]}),要能钻进里层字符串;上限防无限递归
     */
    private String repair(String raw, int depth) {
        // ⚠️ 不能用「没有 http 就直接返回」的短路:现在还要做「结果瘦身」,跟有没有 URL 无关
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
     * 处理一个 JSON 对象:换掉访问不了的 URL,并钻进嵌套的 JSON 字符串继续处理。
     */
    private boolean repairObject(ObjectNode obj, int depth) {
        boolean changed = repairDeadUrls(obj);

        // 嵌套 JSON:MCP 返回值形如 [{"text":"{\"code\":200,...}"}],真正的数据在里层的字符串里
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
     * <p>只处理同一对象里的 URL(通常是一组候选);不同对象的 URL 不混用(那可能是不同的图)。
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
            // ⚠️ 只换「访问不了」的:还能用的保持原样(它们多半是不同尺寸的图,全换成就抹掉了候选语义)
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
     * 探一个地址:HEAD 请求,能拿到 2xx/3xx 就算还活着 —— 只关心在不在,不用把几十 KB 的图下载下来。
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
