package com.quanxiaoha.xiaohaairobot.service;

import com.fasterxml.jackson.core.JsonGenerator;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectWriter;
import com.google.common.cache.Cache;
import com.google.common.cache.CacheBuilder;
import com.quanxiaoha.xiaohaairobot.config.CustomerServiceProperties;
import com.quanxiaoha.xiaohaairobot.support.JsonSupport;
import lombok.extern.slf4j.Slf4j;
import org.springframework.ai.document.Document;
import org.springframework.http.MediaType;
import org.springframework.http.client.JdkClientHttpRequestFactory;
import org.springframework.stereotype.Service;
import org.springframework.web.client.RestClient;
import org.springframework.web.client.RestClientResponseException;

import java.net.http.HttpClient;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Rerank 重排序的实现 —— 调百炼的「文本排序」接口。
 *
 * <p><b>协议</b>({@code POST} 到 {@code api-url}):
 * <pre>
 *   请求:{"model":"qwen3-rerank","input":{"query":"问题","documents":["块1","块2",…]}}
 *   响应:{"output":{"results":[{"index":0,"relevance_score":0.98},…]},"usage":{"total_tokens":337}}
 * </pre>
 * {@code index} 是<b>请求里 {@code documents} 数组的下标</b>(从 0 开始)——
 * 靠它把分数对回原来的块(块的 ID、出处都在原块上,重排只改顺序,不丢信息)。
 *
 * <p>⚠️ <b>请求体里的中文必须转成 {@code \\uXXXX} 转义</b>(见 {@link #WRITER}):
 * 百炼的网关<b>直接拒收</b>带裸 UTF-8 字节的请求体,报的还是一句
 * 「Required body invalid, please check the request body format.」——
 * 看着像 body 写错了,其实是编码问题(实测:同一个 body,转义之后立刻就通了)。
 *
 * <p>⚠️ <b>失败一律降级,绝不抛给上层</b>:接口挂了 / 余额不足 / 响应格式变了,
 * 都退回 RRF 融合顺序 —— 检索链路照常,只是「没精排」而已(见 {@link #rerank})。
 */
@Service
@Slf4j
public class RerankServiceImpl implements RerankService {

    /**
     * 写请求体用的 writer —— <b>非 ASCII 字符一律转成 {@code \\uXXXX}</b>。
     *
     * <p>⚠️ 这是踩出来的坑:百炼网关拒收裸 UTF-8 的请求体(见类注释)。
     * 转义之后请求体是纯 ASCII,网关放行,模型拿到的是一模一样的中文。
     */
    private static final ObjectWriter WRITER = JsonSupport.mapper().writer()
            .with(JsonGenerator.Feature.ESCAPE_NON_ASCII);

    /** 元数据里放重排得分的键名 —— 前端展示来源时能看到「这条排第几、相关度多少」 */
    public static final String SCORE_METADATA_KEY = "rerank_score";

    /** 重排配置 */
    private final CustomerServiceProperties.Rerank config;

    /** 调百炼用的 key(没配就借 embedding 的那把) */
    private final String apiKey;

    /** HTTP 客户端 */
    private final RestClient restClient;

    /**
     * 重排结果的缓存 —— <b>省 token 用</b>。
     *
     * <p>键 = 问题 + 候选块 ID 列表;值 = 排好序的 (块 ID, 分数)。
     * 同一个问题、同样的候选再问一次,直接复用,不再调厂商接口(那是花钱的)。
     */
    private final Cache<String, List<Scored>> cache;

    public RerankServiceImpl(CustomerServiceProperties properties) {
        this.config = properties.getRerank();
        // ⚠️ 借用方向只有这一个:重排没配 key 就借向量的(反过来绝不成立)
        this.apiKey = firstNonBlank(config.getApiKey(), properties.getEmbedding().getApiKey());

        JdkClientHttpRequestFactory factory = new JdkClientHttpRequestFactory(
                HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build());
        factory.setReadTimeout(Duration.ofSeconds(Math.max(1, config.getTimeoutSeconds())));
        this.restClient = RestClient.builder().requestFactory(factory).build();

        this.cache = CacheBuilder.newBuilder()
                .maximumSize(Math.max(1, config.getCacheMaxSize()))
                .expireAfterWrite(Duration.ofSeconds(Math.max(1, config.getCacheTtlSeconds())))
                .build();
    }

    @Override
    public List<Document> rerank(String question, List<Document> candidates) {
        // ⚠️ 开关关掉 = 整个步骤不存在(一个字都不改,连缓存都不查)
        if (!config.isEnabled()) {
            return candidates;
        }
        if (question == null || question.isBlank() || candidates == null || candidates.size() <= 1) {
            // 一条候选不用排(排了也是它自己第一)
            return candidates;
        }
        if (apiKey == null || apiKey.isBlank() || config.getApiUrl() == null || config.getApiUrl().isBlank()) {
            log.warn("[rerank] 没配 API key / 地址,跳过重排(按 RRF 融合顺序)");
            return candidates;
        }

        // ── 1. 切出候选池(池子外面的块排最后,知识不丢)──────────
        // ⚠️ 夹在 [1, 候选数] 之间:配成 0 就当 1 条(总得挑一条),
        //    比候选多就全都要(池子不会比候选还大)。
        int limit = Math.clamp(config.getCandidateLimit(), 1, candidates.size());
        List<Document> pool = new ArrayList<>(candidates.subList(0, limit));
        List<Document> rest = new ArrayList<>(candidates.subList(limit, candidates.size()));

        // ── 2. 查缓存(同一个问题 + 同一批候选,不用再花钱调接口)──
        String cacheKey = cacheKey(question, pool);
        List<Scored> scored = cache.getIfPresent(cacheKey);
        boolean cached = scored != null;
        if (!cached) {
            scored = call(question, pool);
            if (scored == null) {
                // ⚠️ 调用失败 → 退回融合顺序(不抛异常、不中断检索)
                return candidates;
            }
            cache.put(cacheKey, scored);
        }

        // ── 3. 按返回的 index 把分数对回原块,重新排 ──────────────
        List<Document> reranked = new ArrayList<>(candidates.size());
        Set<String> used = new HashSet<>();
        for (Scored item : scored) {
            Document document = byId(pool, item.id());
            if (document == null) {
                continue;
            }
            used.add(document.getId());
            reranked.add(withScore(document, item.score()));
        }
        // ⚠️ 接口没给分的块(理论上不该有)按原顺序补在后面 —— 少一条知识都不能少
        for (Document document : pool) {
            if (!used.contains(document.getId())) {
                reranked.add(document);
            }
        }
        reranked.addAll(rest);

        log.info("[rerank] 重排完成:候选 {} 条(入池 {} 条){},首条分数 {}",
                candidates.size(), pool.size(), cached ? "[命中缓存]" : "", scoreOf(reranked));
        return reranked;
    }

    /**
     * 调一次重排接口。
     *
     * @param question 用户的问题
     * @param pool     候选池
     * @return 排好序的 (块 ID, 分数);<b>失败返回 null</b>(调用方据此退回融合顺序)
     */
    private List<Scored> call(String question, List<Document> pool) {
        Map<String, Object> input = new LinkedHashMap<>();
        input.put("query", question);
        input.put("documents", pool.stream().map(this::textForRerank).toList());

        Map<String, Object> body = new LinkedHashMap<>();
        body.put("model", config.getModel());
        body.put("input", input);

        String raw;
        try {
            String payload = WRITER.writeValueAsString(body);
            raw = restClient.post()
                    .uri(config.getApiUrl())
                    // ⚠️ charset 必须写明:请求体虽然被转义成纯 ASCII 了,
                    //    但厂商仍按 Content-Type 里的 charset 解码
                    .contentType(new MediaType(MediaType.APPLICATION_JSON, StandardCharsets.UTF_8))
                    .header("Authorization", "Bearer " + apiKey)
                    .body(payload)
                    .retrieve()
                    .body(String.class);
        } catch (RestClientResponseException e) {
            // ⚠️ 厂商报错(余额不足 / 模型不存在 / key 无效)时,把原文记下来 ——
            //    「Required body invalid」这种话不带上原文根本没法定位
            log.warn("[rerank] 重排接口报错 httpCode={}, body={}", e.getStatusCode().value(),
                    e.getResponseBodyAsString());
            return null;
        } catch (Exception e) {
            log.warn("[rerank] 重排接口调用失败,按 RRF 融合顺序处理: {}", e.getMessage());
            return null;
        }

        JsonNode root = JsonSupport.readTree(raw);
        if (root == null) {
            log.warn("[rerank] 重排接口返回的不是合法 JSON:{}", raw);
            return null;
        }
        JsonNode results = root.path("output").path("results");
        if (!results.isArray() || results.isEmpty()) {
            log.warn("[rerank] 重排接口没返回排序结果:{}", raw);
            return null;
        }

        List<Scored> scored = new ArrayList<>(results.size());
        for (JsonNode result : results) {
            int index = result.path("index").asInt(-1);
            if (index < 0 || index >= pool.size()) {
                // ⚠️ 下标越界的结果直接丢(别把别的块错位配上)
                continue;
            }
            scored.add(new Scored(pool.get(index).getId(), result.path("relevance_score").asDouble(0.0D)));
        }
        if (scored.isEmpty()) {
            return null;
        }
        log.info("[rerank] 接口返回 {} 条排序,totalTokens={}", scored.size(),
                root.path("usage").path("total_tokens").asInt(0));
        return scored;
    }

    /**
     * 送进重排的正文 —— <b>截断到配置的字符数</b>。
     *
     * <p>⚠️ <b>不截断会把厂商的输入上限顶穿</b>:块是 500 token 一块,
     * 几块加起来就超了单请求上限(超了是<b>整次请求失败</b>,不是「少给几条」)。
     */
    private String textForRerank(Document document) {
        String text = document.getText();
        if (text == null) {
            return "";
        }
        int max = config.getMaxDocChars();
        if (max <= 0 || text.length() <= max) {
            return text;
        }
        return text.substring(0, max);
    }

    /** 把重排得分写进元数据(不动别的元数据) */
    private static Document withScore(Document document, double score) {
        Map<String, Object> metadata = new LinkedHashMap<>(document.getMetadata());
        metadata.put(SCORE_METADATA_KEY, score);
        return document.mutate().metadata(metadata).build();
    }

    /** 按 ID 在候选池里找块 */
    private static Document byId(List<Document> pool, String id) {
        if (id == null) {
            return null;
        }
        for (Document document : pool) {
            if (id.equals(document.getId())) {
                return document;
            }
        }
        return null;
    }

    /** 缓存键 = 问题 + 候选块 ID(换了问题 / 换了候选都会重新算) */
    private static String cacheKey(String question, List<Document> pool) {
        StringBuilder sb = new StringBuilder(question.length() + 32);
        sb.append(question);
        for (Document document : pool) {
            sb.append('|').append(document.getId());
        }
        return sb.toString();
    }

    /** 首条的分数(日志用) */
    private static String scoreOf(List<Document> documents) {
        if (documents.isEmpty()) {
            return "-";
        }
        Object score = documents.get(0).getMetadata().get(SCORE_METADATA_KEY);
        return (score == null) ? "-" : String.format("%.4f", ((Number) score).doubleValue());
    }

    /** 两个 key 取第一个非空的 */
    private static String firstNonBlank(String first, String second) {
        if (first != null && !first.isBlank()) {
            return first;
        }
        return (second == null || second.isBlank()) ? null : second;
    }

    /**
     * 一条块的重排结果 —— 块 ID + 相关性分数。
     *
     * <p>⚠️ <b>只记 ID,不记块本身</b>:缓存里存着块的话,块会被「钉死」在缓存那一刻的状态
     * (文件重新切分之后,缓存里的旧块还在用)。记 ID,命中时按 ID 从当前候选里取 —— 永远是最新的。
     */
    private record Scored(String id, double score) {
    }
}
