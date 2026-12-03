package com.quanxiaoha.xiaohaairobot.service;

import com.quanxiaoha.xiaohaairobot.config.CustomerServiceProperties;
import com.quanxiaoha.xiaohaairobot.domain.mapper.AiCustomerServiceMdStorageMapper;
import com.quanxiaoha.xiaohaairobot.model.vo.customer.RagHitVO;
import com.quanxiaoha.xiaohaairobot.support.KeywordChunkSearch;
import com.quanxiaoha.xiaohaairobot.support.PreciseTermSupport;
import com.quanxiaoha.xiaohaairobot.utils.JsonUtil;
import lombok.extern.slf4j.Slf4j;
import org.springframework.ai.document.Document;
import org.springframework.ai.document.DocumentMetadata;
import org.springframework.ai.vectorstore.SearchRequest;
import org.springframework.ai.vectorstore.VectorStore;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;

/**
 * RAG 检索 —— 把用户的问题变成向量,去向量库里找最像的几块。
 *
 * <p><b>检索链路</b>(三路召回 + 融合):
 * <pre>
 *   问题 ─┬─ 向量召回(语义)───────┐
 *         ├─ 关键词召回(PG 字面)───┼─→ 距离门槛 → RRF 融合 → 同节去重 → 前 N 条
 *         └─ 关键词召回(ES 全文)───┘
 * </pre>
 *
 * <p>⚠️ <b>每一道关卡都在解决一个具体的毛病</b>:
 * <ol>
 *   <li><b>文件状态校验</b>:向量库和 ES 只管数据,不知道文件已经被删了 ——
 *       拿已删文件的知识回答用户,等于拿作废的内容糊弄人;</li>
 *   <li><b>距离门槛(绝对 + 相对)</b>:向量检索永远返回 top-k,哪怕一条都不相关。
 *       绝对门槛挡「完全无关」的,相对门槛(跟「这次最好的那条」比)挡「问不着的」;</li>
 *   <li><b>关键词召回</b>:型号、错误码这类「一个字都不能差」的查询,
 *       光靠语义是不靠谱的(「A3052」和「A3053」的向量几乎重合),得靠字面匹配兜住。
 *       这一路有两个实现:<b>PG 字面匹配</b>(见 {@code KeywordChunkSearch})兜住
 *       「字母 + 数字」那种精确词,<b>ES 全文检索</b>(见 {@code EsChunkService})
 *       兜住中文长句(「加入星球都能享受哪些服务」);</li>
 *   <li><b>同节去重</b>:一节长内容切出来的几块面包屑一模一样,会把 top-k 占满 ——
 *       别的知识点根本没机会露头(表现就是「回答漏了一截」)。</li>
 * </ol>
 *
 * <p>⚠️ <b>向量库用 Spring AI 的 {@link VectorStore}(PGvector 实现)</b>,
 * 相似度检索、距离阈值、按主键 upsert 都是它做的,不用自己写 SQL。
 */
@Service
@Slf4j
public class RagService {

    /**
     * RRF 的常数 —— 排名的「平滑项」。
     *
     * <p>标准做法取 60:名次靠后的贡献被压得很小,免得「排第一」这件事本身
     * 盖过「两路都命中」这件事。
     */
    private static final int RRF_K = 60;

    /** 向量库 */
    private final VectorStore vectorStore;

    /** 问答文件 Mapper(过滤「文件还在不在」要用) */
    private final AiCustomerServiceMdStorageMapper mdMapper;

    /** 关键词召回(PG 字面匹配那一路) */
    private final KeywordChunkSearch keywordChunkSearch;

    /** 关键词召回(ES 全文检索那一路) */
    private final EsChunkService esChunkService;

    /** 检索条数(默认) */
    private final int defaultTopK;

    /** 余弦距离的绝对门槛:超过它的命中直接丢掉 */
    private final double maxDistance;

    /** 余弦距离的相对门槛:比「最好的那条」差这么多的一律丢掉 */
    private final double distanceMargin;

    /** 同一个小节最多保留几条 */
    private final int maxChunksPerSection;

    /** 要不要启用关键词召回(PG 字面那一路) */
    private final boolean keywordRecall;

    /** 要不要启用 ES 全文召回(那一路) */
    private final boolean esRecall;

    /** ES 那一路至少召回多少条候选 */
    private final int esRecallSize;

    /**
     * 多取几倍再过滤。
     *
     * <p>⚠️ <b>为什么要多取</b>:向量库里检索出来的候选,可能属于「已经被删掉 / 还没处理完」的文件
     * (文件的状态在文件表里,向量库自己不知道)。所以先多取几条,
     * 过滤掉不合格的之后还够 {@code topK} 条。
     */
    private final int overFetch;

    public RagService(VectorStore vectorStore,
                      AiCustomerServiceMdStorageMapper mdMapper,
                      KeywordChunkSearch keywordChunkSearch,
                      EsChunkService esChunkService,
                      CustomerServiceProperties properties) {
        this.vectorStore = vectorStore;
        this.mdMapper = mdMapper;
        this.keywordChunkSearch = keywordChunkSearch;
        this.esChunkService = esChunkService;
        this.defaultTopK = properties.getVectorize().getTopK();
        this.maxDistance = properties.getVectorize().getMaxDistance();
        this.distanceMargin = properties.getVectorize().getDistanceMargin();
        this.maxChunksPerSection = properties.getVectorize().getMaxChunksPerSection();
        this.keywordRecall = properties.getVectorize().isKeywordRecall();
        this.esRecall = properties.getElasticsearch().isRecallEnabled();
        this.esRecallSize = properties.getElasticsearch().getRecallSize();
        this.overFetch = 4;
    }

    /**
     * 检索知识库。
     *
     * @param question 用户的问题
     * @param kbId     知识库 ID;null = 不按知识库过滤
     * @param topK     取几条;<=0 用配置的默认值
     * @return 命中列表(最相关的在前);检索不到返回空列表
     */
    public List<RagHitVO> search(String question, Long kbId, int topK) {
        if (question == null || question.isBlank()) {
            return List.of();
        }
        int limit = (topK > 0) ? topK : defaultTopK;

        // ── 1. 召回 ─────────────────────────────────────────────
        //    ⚠️ **别在这里就返回**:向量召回为空,恰恰是关键词召回该上场的时候 ——
        //    「A3052 支持蓝牙吗」这种查询,向量那边可能一条都不给(距离都超门槛了),
        //    但字面匹配能精准命中。直接返回的话,精确查询就永远捞不回来了。
        List<Document> candidates = vectorCandidates(question, limit * overFetch);
        //    ES 全文召回 —— 兜住中文长句(向量容易「问不着」的那种)
        List<Document> esHits = esCandidates(question, kbId, limit);

        // ⚠️ 只留下「文件还在、已完成、知识库对得上」的块 ——
        //    文件的状态在文件表里(可能刚被删掉),向量库和 ES 自己都不知道。
        //    ⚠️ 两路的候选要**合在一起**核对:ES 命中的文件可能没出现在向量候选里
        //    (向量那边一条都没召回),漏了它就等于没过滤。
        Set<Long> aliveIds = aliveMdStorageIds(concat(candidates, esHits), kbId);
        List<Document> alive = candidates.stream()
                .filter(candidate -> aliveIds.contains(mdStorageIdOf(candidate)))
                .collect(Collectors.toList());
        List<Document> aliveEs = esHits.stream()
                .filter(hit -> aliveIds.contains(mdStorageIdOf(hit)))
                .collect(Collectors.toList());

        // ── 2. 距离门槛(绝对 + 相对)──────────────────────────────
        List<Document> relevant = filterByDistance(alive);

        // ── 3. 关键词召回(PG 字面那一路)─────────────────────────
        //    ⚠️ 没有精确词就不查:普通问题(「怎么加入星球」)不需要多跑一次 SQL
        List<String> terms = keywordRecall ? PreciseTermSupport.extract(question) : List.of();
        List<Document> keywordHits = terms.isEmpty()
                ? List.of()
                : keywordChunkSearch.search(terms, kbId, limit * overFetch);

        // ── 4. 三路结果融合(RRF)──────────────────────────────────
        List<Document> fused = fuse(relevant, keywordHits, aliveEs);

        // ── 5. 同节去重 + 取前 N 条 ───────────────────────────────
        List<RagHitVO> hits = select(fused, limit);

        log.info("[rag] 检索「{}」命中 {} 条(向量候选 {} 条,PG 关键词 {} 条,ES 关键词 {} 条,最近距离 {})",
                abbreviate(question), hits.size(), candidates.size(), keywordHits.size(), aliveEs.size(),
                hits.isEmpty() || hits.get(0).getDistance() == null
                        ? "-" : String.format("%.4f", hits.get(0).getDistance()));
        return hits;
    }

    /**
     * ES 全文召回 —— 按字面词去 ES 索引里找最像的几块。
     *
     * <p>⚠️ <b>这一路和 PG 字面那一路是互补的,不是重复</b>:
     * PG 那条只认「字母 + 数字」的精确词(型号、错误码),
     * ES 这条走中文分词,兜的是「加入星球都能享受哪些服务」这种长句 ——
     * 向量检索在这类问句上常常「问不着」(距离超门槛),字面反而能精准命中。
     *
     * @param question 用户的问题
     * @param kbId     知识库 ID;null = 不按知识库过滤
     * @param limit    要几条(最终要乘上多取倍数)
     * @return ES 命中的块;ES 不可用 = 空列表
     */
    private List<Document> esCandidates(String question, Long kbId, int limit) {
        if (!esRecall) {
            return List.of();
        }
        int size = Math.max(limit * overFetch, esRecallSize);
        try {
            return esChunkService.search(question, kbId, size);
        } catch (RuntimeException e) {
            // ⚠️ ES 挂了不能影响向量那一路(它自己已经吞掉了大部分异常,这里是兜底)
            log.warn("[rag] ES 关键词召回失败,按「没查到知识」处理: {}", e.getMessage());
            return List.of();
        }
    }

    /** 两段候选拼成一段(核对「文件还在不在」时要一起看) */
    private static List<Document> concat(List<Document> first, List<Document> second) {
        if (first.isEmpty()) {
            return second;
        }
        if (second.isEmpty()) {
            return first;
        }
        List<Document> all = new ArrayList<>(first.size() + second.size());
        all.addAll(first);
        all.addAll(second);
        return all;
    }

    /**
     * 向量召回 —— 按语义找最像的几块。
     *
     * @param question 用户的问题
     * @param limit    最多取几条
     * @return 候选块(按距离从近到远)
     */
    private List<Document> vectorCandidates(String question, int limit) {
        // ⚠️ 相似度阈值 = 1 - 距离阈值:框架的 SearchRequest 用的是「相似度」(0~1),
        //    项目配置的是「余弦距离」(越小越像),换算一下再用。
        //    ⚠️ 必须夹在 [0,1] 里:框架会校验,超了直接抛异常
        //    (配置成「什么都要」时就是 0 —— 距离 ≥ 1 的本来就不相关,不要也罢)。
        double similarity = Math.clamp(1.0D - maxDistance, 0.0D, 1.0D);
        SearchRequest request = SearchRequest.builder()
                .query(question)
                .topK(limit)
                .similarityThreshold(similarity)
                .build();

        try {
            // ⚠️ 检索失败<b>不能</b>让整个对话失败:没有知识库也能聊天,
            //    只是答不了知识库里的内容。记一条 WARN 就走「无知识」的路子。
            return vectorStore.similaritySearch(request);
        } catch (RuntimeException e) {
            log.warn("[rag] 知识库检索失败,按「没查到知识」处理: {}", e.getMessage());
            return List.of();
        }
    }

    /**
     * 距离门槛 —— 绝对 + 相对。
     *
     * <p>⚠️ <b>相对门槛是拿「这次最好的那条」当尺子</b>:同一个问题,
     * 最相关的块和「问不着的」那几块之间的距离差是有规律的,差得远的都是噪音。
     * 拿最相关的当尺子,门槛就跟着语料、跟着 embedding 模型自己适应了。
     *
     * @param candidates 候选块(按距离从近到远)
     * @return 过了门槛的块
     */
    private List<Document> filterByDistance(List<Document> candidates) {
        if (candidates.isEmpty()) {
            return List.of();
        }
        double best = candidates.stream()
                .mapToDouble(RagService::distanceOf)
                .filter(d -> !Double.isInfinite(d))
                .min()
                .orElse(Double.MAX_VALUE);
        double cut = best + distanceMargin;

        List<Document> kept = new ArrayList<>(candidates.size());
        for (Document candidate : candidates) {
            double distance = distanceOf(candidate);
            if (Double.isInfinite(distance)) {
                continue;
            }
            // 绝对门槛:完全无关的,直接丢掉
            if (distance > maxDistance) {
                continue;
            }
            // 相对门槛:跟最好的那条差太远的,丢掉
            if (distanceMargin > 0 && distance > cut) {
                continue;
            }
            kept.add(candidate);
        }
        return kept;
    }

    /**
     * 三路召回的结果融合 —— RRF(Reciprocal Rank Fusion)。
     *
     * <p>⚠️ <b>为什么用排名而不是分数</b>:各路的分数根本不可比 ——
     * 向量那边是余弦距离,PG 字面那边是「命中了几个词」,ES 那边是 BM25 分数。
     * RRF 只看名次:每一路都按名次给分({@code 1/(60 + 名次)}),
     * <b>多路都命中的块,分数是相加的</b> —— 它自然就排到前面去了。
     *
     * <p>⚠️ <b>「同一个块」的判定靠的是文档 ID</b> ——
     * 向量库和 ES 里存的是同一批块、ID 相同(见 {@code MdVectorizeService#deterministicId}）,
     * 所以三路的结果能按 ID 对上。
     *
     * @param vectorHits  向量召回的结果(按距离从近到远)
     * @param keywordHits PG 字面召回的结果(按命中词数从多到少)
     * @param esHits      ES 全文召回的结果(按 BM25 分数从高到低)
     * @return 融合后的顺序
     */
    private static List<Document> fuse(List<Document> vectorHits,
                                       List<Document> keywordHits,
                                       List<Document> esHits) {
        List<List<Document>> routes = new ArrayList<>(3);
        routes.add(vectorHits);
        routes.add(keywordHits);
        routes.add(esHits);

        // ⚠️ 只有一路有东西的时候,直接返回它 —— 没必要走一遍打分,
        //    顺序也不会变(名次没变,分数就没变)
        List<List<Document>> nonEmpty = routes.stream().filter(route -> !route.isEmpty()).toList();
        if (nonEmpty.size() <= 1) {
            return nonEmpty.isEmpty() ? List.of() : nonEmpty.get(0);
        }

        Map<String, Double> scores = new LinkedHashMap<>();
        Map<String, Document> documents = new LinkedHashMap<>();

        for (List<Document> route : routes) {
            for (int i = 0; i < route.size(); i++) {
                Document document = route.get(i);
                // ⚠️ putIfAbsent:同一个块多路都命中时,留下<b>向量</b>那一份 ——
                //    它带着 distance 元数据(关键词那两份没有)
                documents.putIfAbsent(document.getId(), document);
                scores.merge(document.getId(), 1.0D / (RRF_K + i + 1), Double::sum);
            }
        }

        return scores.entrySet().stream()
                .sorted((a, b) -> {
                    int byScore = Double.compare(b.getValue(), a.getValue());
                    if (byScore != 0) {
                        return byScore;
                    }
                    // 同分:距离小的排前面(关键词召回的块没有距离,当无穷大)
                    return Double.compare(distanceOf(documents.get(a.getKey())),
                            distanceOf(documents.get(b.getKey())));
                })
                .map(entry -> documents.get(entry.getKey()))
                .collect(Collectors.toList());
    }

    /**
     * 挑出要喂给模型的那几条 —— 同节去重 + 取前 N 条。
     *
     * <p>⚠️ <b>「同节去重」是偏好,不是硬上限</b>:一节长内容切出来的几块面包屑一模一样,
     * 全占着 top-k 的话,别的知识点根本没机会露头(表现就是「回答漏了一截」)。
     * 但如果按这个限制挑完还不够数,就<b>放开限制再补一轮</b> ——
     * 宁可多给几条相关的,也不能少给模型知识。
     *
     * @param fused 融合后的块
     * @param limit 最多几条
     * @return 命中列表
     */
    private List<RagHitVO> select(List<Document> fused, int limit) {
        Set<String> chosen = new HashSet<>();
        Map<String, Integer> perSection = new HashMap<>();
        List<RagHitVO> hits = new ArrayList<>();

        // ── 第一轮:每个小节最多 maxChunksPerSection 条 ──
        for (Document document : fused) {
            if (hits.size() >= limit) {
                break;
            }
            if (chosen.contains(document.getId())) {
                continue;
            }
            String section = sectionKey(document);
            if (section != null && maxChunksPerSection > 0) {
                int used = perSection.getOrDefault(section, 0);
                if (used >= maxChunksPerSection) {
                    // ⚠️ 这一节的份额用完了 —— 先跳过。
                    //    ⚠️ **别在这里就把它记进「已选」**:第二轮要靠这个把它们补回来
                    //    (多样性是偏好,不是硬上限)
                    continue;
                }
                perSection.put(section, used + 1);
            }
            chosen.add(document.getId());
            hits.add(toHit(document));
        }

        // ── 第二轮:放开限制补齐(多样性不够数的时候,知识优先)──
        if (hits.size() < limit) {
            for (Document document : fused) {
                if (hits.size() >= limit) {
                    break;
                }
                if (!chosen.add(document.getId())) {
                    continue;
                }
                hits.add(toHit(document));
            }
        }
        return hits;
    }

    /**
     * 块所属的「小节」—— 用来做同节去重。
     *
     * <p>⚠️ 拿的是切块时存进去的<b>标题路径(面包屑)</b>
     * (见 {@code MarkdownChunker}):同一个问答切出来的几块,面包屑一模一样。
     *
     * @param document 块
     * @return 小节标识;没有标题路径(整段纯文本)返回 null —— 那就不参与去重
     */
    private static String sectionKey(Document document) {
        Object heading = document.getMetadata().get("heading");
        if (heading == null) {
            return null;
        }
        String value = String.valueOf(heading).strip();
        return value.isEmpty() ? null : value;
    }

    /**
     * 候选里涉及的这些文件,哪些还「活着」—— 没删、已完成、知识库对得上。
     *
     * @param candidates 候选块
     * @param kbId       知识库 ID;null = 不按知识库过滤
     * @return 活着的文件 ID 集合
     */
    private Set<Long> aliveMdStorageIds(List<Document> candidates, Long kbId) {
        List<Long> ids = candidates.stream()
                .map(candidate -> mdStorageIdOf(candidate))
                .filter(java.util.Objects::nonNull)
                .distinct()
                .toList();
        if (ids.isEmpty()) {
            return Set.of();
        }
        try {
            return Set.copyOf(mdMapper.selectAliveIds(JsonUtil.toJsonString(ids), kbId,
                    AiCustomerServiceMdStorageMapper.STATUS_COMPLETED));
        } catch (RuntimeException e) {
            // ⚠️ 查不到就当都不活着 —— 宁可少给知识,别给错的知识
            log.warn("[rag] 校验文件状态失败,按「没有可用知识」处理:{}", e.getMessage());
            return Set.of();
        }
    }

    /** 块所属的文件 ID */
    private static Long mdStorageIdOf(Document document) {
        return longValue(document.getMetadata().get("mdStorageId"));
    }

    /** 块的距离(越小越像);没有就是无穷大 */
    private static double distanceOf(Document document) {
        Object distance = document.getMetadata().get(DocumentMetadata.DISTANCE.value());
        if (distance instanceof Number number) {
            return number.doubleValue();
        }
        if (distance == null) {
            return Double.MAX_VALUE;
        }
        try {
            return Double.parseDouble(String.valueOf(distance));
        } catch (NumberFormatException e) {
            return Double.MAX_VALUE;
        }
    }

    /** 命中块 → 展示用的 VO */
    private static RagHitVO toHit(Document candidate) {
        Map<String, Object> metadata = candidate.getMetadata();
        Map<String, Object> plain = new LinkedHashMap<>(metadata);
        Object distance = plain.remove(DocumentMetadata.DISTANCE.value());
        return RagHitVO.builder()
                .id(candidate.getId())
                .mdStorageId(longValue(metadata.get("mdStorageId")))
                .originalFileName(asString(metadata.get("originalFileName")))
                .chunkIndex(intValue(metadata.get("chunkIndex")))
                .heading(asString(metadata.get("heading")))
                .content(candidate.getText())
                .metadata(JsonUtil.toJsonString(plain))
                .distance(distance == null ? null : ((Number) distance).doubleValue())
                .build();
    }

    /** 元数据里的数字 → long */
    private static Long longValue(Object value) {
        if (value instanceof Number number) {
            return number.longValue();
        }
        if (value == null) {
            return null;
        }
        try {
            return Long.valueOf(String.valueOf(value));
        } catch (NumberFormatException e) {
            return null;
        }
    }

    /** 元数据里的数字 → int */
    private static Integer intValue(Object value) {
        Long number = longValue(value);
        return (number == null) ? null : number.intValue();
    }

    /** 元数据里的字符串 */
    private static String asString(Object value) {
        return (value == null) ? null : String.valueOf(value);
    }

    /**
     * 把命中的知识块拼成一段可以喂给模型的「知识库内容」。
     *
     * <p>⚠️ <b>每块都要标出处</b>(文件名 + 章节):模型照着知识回答时,前端要能告诉用户
     * 「这句是知识库里哪一条说的」——不然用户没法判断可不可信。
     *
     * @param hits 命中列表
     * @return 拼好的上下文;没有命中返回空串
     */
    public String buildContext(List<RagHitVO> hits) {
        if (hits == null || hits.isEmpty()) {
            return "";
        }
        StringBuilder sb = new StringBuilder();
        sb.append("以下是知识库中的相关内容,请<b>优先依据这些内容回答</b>,")
                .append("内容里没有的不要瞎编:\n\n");
        int index = 1;
        for (RagHitVO hit : hits) {
            sb.append('[').append(index++).append("] 来源：")
                    .append(hit.getOriginalFileName() == null ? "知识库" : hit.getOriginalFileName())
                    .append('\n').append(hit.getContent()).append("\n\n");
        }
        return sb.toString();
    }

    /** 日志里截断问题文本 */
    private static String abbreviate(String text) {
        if (text == null) {
            return "";
        }
        return (text.length() <= 40) ? text : text.substring(0, 40) + "…";
    }
}
