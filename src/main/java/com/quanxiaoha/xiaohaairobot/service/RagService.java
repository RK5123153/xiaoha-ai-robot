package com.quanxiaoha.xiaohaairobot.service;

import com.quanxiaoha.xiaohaairobot.config.CustomerServiceProperties;
import com.quanxiaoha.xiaohaairobot.domain.mapper.AiCustomerServiceMdStorageMapper;
import com.quanxiaoha.xiaohaairobot.model.vo.customer.RagHitVO;
import com.quanxiaoha.xiaohaairobot.support.KeywordChunkSearch;
import com.quanxiaoha.xiaohaairobot.support.KnowledgeMetadata;
import com.quanxiaoha.xiaohaairobot.support.PreciseTermSupport;
import com.quanxiaoha.xiaohaairobot.support.RrfFusion;
import com.quanxiaoha.xiaohaairobot.utils.JsonUtil;
import lombok.extern.slf4j.Slf4j;
import org.springframework.ai.document.Document;
import org.springframework.ai.document.DocumentMetadata;
import org.springframework.ai.vectorstore.SearchRequest;
import org.springframework.ai.vectorstore.VectorStore;
import org.springframework.ai.vectorstore.filter.Filter;
import org.springframework.ai.vectorstore.filter.FilterExpressionBuilder;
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
 * <p><b>检索链路</b>(三路召回 + 融合 + 可选精排):
 * <pre>
 *   问题 ─┬─ 向量召回(语义)───────┐
 *         ├─ 关键词召回(PG 字面)───┼─→ 距离门槛 → RRF 融合 → 同节去重 → 前 N 条
 *         └─ 关键词召回(ES 全文)───┘
 * </pre>
 *
 * <p>⚠️ <b>开了 Rerank 之后,链路多一截「精排」</b>:
 * <pre>
 *   … RRF 融合 → 多样性挑选(候选池)→ <b>Rerank 精排</b> → 前 TopN 条
 * </pre>
 * 融合只看得见「名次」,看不见正文 —— 「哪条最能回答这个问题」得让模型把
 * 问题和候选<b>放在一起</b>判断(见 {@link RerankService})。
 * 这一步是可选的:关掉 / 调用失败,链路退回融合顺序(见 {@code RerankServiceImpl})。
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
 * <p>⚠️ <b>融合用的是「名次」,不是「分数」</b>:三路的分数根本不可比
 * (向量那边是余弦距离、PG 那边是「命中了几个词」、ES 那边是 BM25 分数)，
 * 直接相加排序等于给某一路偷偷加权。RRF 只看名次 —— 详见 {@link RrfFusion}。
 *
 * <p>⚠️ <b>多知识库隔离:三路都得过滤,少一路就漏一路</b>:
 * <pre>
 *   问「星球的退款政策」 → 只查星球库
 *                          ├─ 向量路:eq(kbId, 1)   ← 进 SQL 的过滤
 *                          ├─ PG 字面路:m.kb_id = 1
 *                          └─ ES 全文路:kb_id == "1"
 * </pre>
 * 哪一路漏了过滤,另一个业务的 FAQ 就从那一路溜进上下文 ——
 * 表现就是「问星球的退款政策,商城那条也一起答了」。
 * <p>向量路的过滤<b>必须进 SQL</b>:捞回来再筛的话,top-k 先被别的库占满,
 * 本库最相关的几条排在第 20 名开外,压根没进候选池(见 {@link #kbFilter(Long)})。
 * <p>三路的过滤都只是「快筛」,<b>最终以文件表为准</b>:
 * 检索回来的块要回文件表核对一遍(还在不在 / 是不是这个库的),
 * 见 {@link #aliveMdStorageIds(List, Long)}。
 *
 * <p>⚠️ <b>「捞多深」和「融合参数」是可以调的</b>(见 {@code app.customer-service.retrieval.*}):
 * 每路捞多深直接决定「同一个块能不能在两路里都出现」,而那正是 RRF 加分的唯一来源 ——
 * 捞得不够深,融合就退化成「把两堆结果拼在一起」。调参的时候看
 * {@code [rag] 融合结果} 那行日志(来源里的 {@code +} 就是加分生效了)。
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
     * 盖过「两路都命中」这件事。可配置(见 {@code app.customer-service.retrieval.rrf-k})。
     */
    private final int rrfK;

    /**
     * 多取几倍再过滤。
     *
     * <p>⚠️ <b>为什么要多取</b>:向量库里检索出来的候选,可能属于「已经被删掉 / 还没处理完」的文件
     * (文件的状态在文件表里,向量库自己不知道)。所以先多取几条,
     * 过滤掉不合格的之后还够 {@code topK} 条。
     */
    private static final int OVER_FETCH = 4;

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

    /** 要不要启用混合检索(关掉 = 只走向量那一路) */
    private final boolean hybridEnabled;

    /** 每路捞多深的底线(见 {@code app.customer-service.retrieval.*-top-k}) */
    private final int vectorTopK;
    private final int keywordTopK;
    private final int esTopK;

    /** Rerank 精排(可选的一步) */
    private final RerankService rerankService;

    /** 要不要启用 Rerank 精排 */
    private final boolean rerankEnabled;

    /** 精排的候选池多大(送进重排的块数) */
    private final int rerankCandidateLimit;

    /** 重排后最终喂给模型的块数 */
    private final int rerankTopN;

    public RagService(VectorStore vectorStore,
                      AiCustomerServiceMdStorageMapper mdMapper,
                      KeywordChunkSearch keywordChunkSearch,
                      EsChunkService esChunkService,
                      RerankService rerankService,
                      CustomerServiceProperties properties) {
        this.vectorStore = vectorStore;
        this.mdMapper = mdMapper;
        this.keywordChunkSearch = keywordChunkSearch;
        this.esChunkService = esChunkService;
        this.rerankService = rerankService;
        this.defaultTopK = properties.getVectorize().getTopK();
        this.maxDistance = properties.getVectorize().getMaxDistance();
        this.distanceMargin = properties.getVectorize().getDistanceMargin();
        this.maxChunksPerSection = properties.getVectorize().getMaxChunksPerSection();
        this.keywordRecall = properties.getVectorize().isKeywordRecall();
        this.esRecall = properties.getElasticsearch().isRecallEnabled();
        this.hybridEnabled = properties.getRetrieval().isHybridEnabled();
        this.rrfK = properties.getRetrieval().getRrfK();
        this.vectorTopK = properties.getRetrieval().getVectorTopK();
        this.keywordTopK = properties.getRetrieval().getKeywordTopK();
        this.esTopK = properties.getRetrieval().getEsTopK();
        this.rerankEnabled = properties.getRerank().isEnabled();
        this.rerankCandidateLimit = properties.getRerank().getCandidateLimit();
        this.rerankTopN = properties.getRerank().getTopN();
    }

    /**
     * 检索知识库。
     *
     * <p>⚠️ <b>知识库隔离是「三路都要过滤」的事</b>:向量路、PG 字面路、ES 全文路,
     * 哪一路漏了过滤,别的业务的 FAQ 就会从那一路溜进上下文 ——
     * 表现就是「问星球的退款政策,商城那条也一起答了」。
     *
     * @param question 用户的问题
     * @param kbId     知识库 ID;null = 不按知识库过滤(查全部)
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
        //    ⚠️ 向量路**带上知识库过滤**:过滤条件是进 SQL 的,不是捞回来再筛 ——
        //    捞回来再筛的话,top-k 先被别的库占满了,本库最好的那几条反而挤不进来
        //    (症状:「明明有这条知识,却说查不到」)。
        List<Document> candidates = vectorCandidates(question, kbId, candidateDepth(vectorTopK, limit));
        //    ES 全文召回 —— 兜住中文长句(向量容易「问不着」的那种)
        //    ⚠️ 两个开关都关掉时**连查都不查**:ES 是一次网络往返,关掉了还去查纯属浪费
        List<Document> esHits = (hybridEnabled && esRecall)
                ? esCandidates(question, kbId, candidateDepth(esTopK, limit))
                : List.of();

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
        //    ⚠️ 混合检索关掉时,连词都不提取 —— 这一路整个不参与
        List<String> terms = (hybridEnabled && keywordRecall)
                ? PreciseTermSupport.extract(question)
                : List.of();
        List<Document> keywordHits = terms.isEmpty()
                ? List.of()
                : keywordChunkSearch.search(terms, kbId, candidateDepth(keywordTopK, limit));

        // ── 4. 三路结果融合(RRF)──────────────────────────────────
        //    ⚠️ 路的**顺序**有讲究:靠前的路那份文档留作底稿(它带着 distance 元数据)
        Map<String, List<Document>> routes = new LinkedHashMap<>();
        routes.put("V", relevant);
        routes.put("K", keywordHits);
        routes.put("E", aliveEs);
        RrfFusion.Result fusion = RrfFusion.fuse(routes, rrfK);

        // ── 5. Rerank 精排(可选)───────────────────────────────
        //    ⚠️ 这一步是「锦上添花」:关掉 / 调用失败,走的还是融合顺序(见 RerankServiceImpl)。
        //    ⚠️ 先做「多样性挑选」再送进精排:不然候选池会被同一个小节的几块占满
        //    (它们内容几乎一样,占的是名额,不占信息量)。
        List<RagHitVO> hits;
        if (rerankEnabled) {
            List<Document> pool = diversify(fusion.documents(), rerankCandidateLimit);
            List<Document> reranked;
            try {
                reranked = rerankService.rerank(question, pool);
            } catch (RuntimeException e) {
                // ⚠️ 重排炸了不能拖垮整条检索链路:退回融合顺序,照常往下走
                log.warn("[rag] Rerank 精排失败,按 RRF 融合顺序处理: {}", e.getMessage());
                reranked = pool;
            }
            // ⚠️ 重排后只取前 topN 条:上下文越干净,模型越不容易被无关内容带偏
            //    (token 也更省 —— 这是「多召回 + 精排 + 少喂」这条链路的收益所在)。
            //    ⚠️ topN 是**上限**:请求里显式给的 topK 更大也不作数(要更多就调大 top-n)。
            //    ⚠️ topN 至少给 1:配成 0 的话会一条知识都不喂给模型(问什么都是「没查到」)。
            //    ⚠️ Math.clamp 要求「下限 ≤ 上限」,limit 可能是 0(top-k 配成 0)——
            //    上限先夹到 1,否则 clamp 直接抛 IllegalArgumentException。
            int finalLimit = Math.clamp(rerankTopN, 1, Math.max(1, limit));
            hits = diversify(reranked, finalLimit).stream()
                    .map(RagService::toHit)
                    .toList();
        } else {
            // ── 6. 同节去重 + 取前 N 条 ─────────────────────────────
            hits = diversify(fusion.documents(), limit).stream()
                    .map(RagService::toHit)
                    .toList();
        }

        log.info("[rag] 检索「{}」命中 {} 条(向量候选 {} 条,PG 关键词 {} 条,ES 关键词 {} 条,最近距离 {})",
                abbreviate(question), hits.size(), candidates.size(), keywordHits.size(), aliveEs.size(),
                hits.isEmpty() || hits.get(0).getDistance() == null
                        ? "-" : String.format("%.4f", hits.get(0).getDistance()));
        // ⚠️ 把融合结果的前几名连同「哪一路、第几名」打出来 ——
        //    调 RRF 的参数全靠它:光看「命中了几条」是看不出融合有没有起作用的。
        //    ⚠️ 是 DEBUG 级(本机 application-local.yml 已经开着):生产开着的话每问一句就刷一行。
        log.debug("[rag] 融合结果(k={}): {}", rrfK, describe(fusion, hits));
        return hits;
    }

    /**
     * 这一路要捞多少条候选。
     *
     * <p>公式:{@code max(配置的底线, 要给的条数 × 4)}。
     *
     * <p>⚠️ <b>为什么不能少于「要给的条数 × 4」</b>:捞回来的候选后面还要筛
     * (文件状态、距离门槛),筛完不一定够填满 top-k。
     *
     * @param configured 配置里的底线(见 {@code app.customer-service.retrieval.*-top-k})
     * @param limit      最终要给的条数
     * @return 候选条数
     */
    private static int candidateDepth(int configured, int limit) {
        return Math.max(configured, limit * OVER_FETCH);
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
     * @param size     捞多少条候选
     * @return ES 命中的块;ES 不可用 = 空列表
     */
    private List<Document> esCandidates(String question, Long kbId, int size) {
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
     * @param kbId     知识库 ID;null = 不按知识库过滤(查全部)
     * @param limit    最多取几条
     * @return 候选块(按距离从近到远)
     */
    private List<Document> vectorCandidates(String question, Long kbId, int limit) {
        // ⚠️ 相似度阈值 = 1 - 距离阈值:框架的 SearchRequest 用的是「相似度」(0~1),
        //    项目配置的是「余弦距离」(越小越像),换算一下再用。
        //    ⚠️ 必须夹在 [0,1] 里:框架会校验,超了直接抛异常
        //    (配置成「什么都要」时就是 0 —— 距离 ≥ 1 的本来就不相关,不要也罢)。
        double similarity = Math.clamp(1.0D - maxDistance, 0.0D, 1.0D);
        SearchRequest request = SearchRequest.builder()
                .query(question)
                .topK(limit)
                .similarityThreshold(similarity)
                .filterExpression(kbFilter(kbId))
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
     * 知识库过滤条件 —— <b>进 SQL 的过滤</b>,不是捞回来再筛。
     *
     * <p>⚠️ <b>为什么必须在数据库里筛</b>:向量检索返回的是「全库里最近的 N 条」。
     * 两个库各有几百条的时候,另一个库的块会把 top-k 占满 ——
     * 本库最相关的那几条排在第 20 名开外,压根没进候选池。
     * 捞回来再按库筛,结果就是「明明有这条知识,却说查不到」。
     *
     * <p>⚠️ <b>值必须是数字</b>:{@link KnowledgeMetadata#KB_ID} 写进元数据的是
     * {@code Long}(JSON 里是 {@code 1}),拿字符串比会一条都匹配不上
     * (jsonpath 变成 {@code $.kbId == "1"},而库里存的是数字)。
     *
     * @param kbId 知识库 ID;null = 不按知识库过滤
     * @return 过滤条件;{@code kbId} 为 null 时返回 null(框架表示「不过滤」)
     */
    private static Filter.Expression kbFilter(Long kbId) {
        if (kbId == null) {
            return null;
        }
        return new FilterExpressionBuilder().eq(KnowledgeMetadata.KB_ID, kbId).build();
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
     * 挑出要喂给模型的那几条 —— 同节去重 + 取前 N 条。
     *
     * <p>⚠️ <b>「同节去重」是偏好,不是硬上限</b>:一节长内容切出来的几块面包屑一模一样,
     * 全占着 top-k 的话,别的知识点根本没机会露头(表现就是「回答漏了一截」)。
     * 但如果按这个限制挑完还不够数,就<b>放开限制再补一轮</b> ——
     * 宁可多给几条相关的,也不能少给模型知识。
     *
     * @param fused 融合后的块
     * @param limit 最多几条
     * @return 挑出来的块(顺序 = 入参顺序)
     */
    private List<Document> diversify(List<Document> fused, int limit) {
        Set<String> chosen = new HashSet<>();
        Map<String, Integer> perSection = new HashMap<>();
        List<Document> picked = new ArrayList<>();

        // ── 第一轮:每个小节最多 maxChunksPerSection 条 ──
        for (Document document : fused) {
            if (picked.size() >= limit) {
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
            picked.add(document);
        }

        // ── 第二轮:放开限制补齐(多样性不够数的时候,知识优先)──
        if (picked.size() < limit) {
            for (Document document : fused) {
                if (picked.size() >= limit) {
                    break;
                }
                if (!chosen.add(document.getId())) {
                    continue;
                }
                picked.add(document);
            }
        }
        return picked;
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
        Object heading = document.getMetadata().get(KnowledgeMetadata.HEADING);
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
        return longValue(document.getMetadata().get(KnowledgeMetadata.MD_STORAGE_ID));
    }

    /**
     * 块的距离(越小越像);没有距离元数据就是<b>无穷大</b>。
     *
     * <p>⚠️ 用无穷大(而不是 {@code Double.MAX_VALUE}):门槛那一关靠
     * {@code Double.isInfinite(distance)} 把「没有距离」的块剔掉 ——
     * 用 MAX_VALUE 的话这个判断永远不成立,得靠「MAX_VALUE > 门槛」兜,
     * 门槛一旦配成无穷大就漏了。
     */
    private static double distanceOf(Document document) {
        return RrfFusion.distanceOrInfinity(document);
    }

    /** 命中块 → 展示用的 VO */
    private static RagHitVO toHit(Document candidate) {
        Map<String, Object> metadata = candidate.getMetadata();
        Map<String, Object> plain = new LinkedHashMap<>(metadata);
        // ⚠️ 距离从元数据里摘掉:它单独放在 VO 的 distance 字段上,
        //    留在 metadata 里会被一起序列化给前端(重复一遍,还容易被当成业务字段)
        plain.remove(DocumentMetadata.DISTANCE.value());
        return RagHitVO.builder()
                .id(candidate.getId())
                .mdStorageId(longValue(metadata.get(KnowledgeMetadata.MD_STORAGE_ID)))
                .originalFileName(asString(metadata.get(KnowledgeMetadata.ORIGINAL_FILE_NAME)))
                .chunkIndex(intValue(metadata.get(KnowledgeMetadata.CHUNK_INDEX)))
                .heading(asString(metadata.get(KnowledgeMetadata.HEADING)))
                .content(candidate.getText())
                .metadata(JsonUtil.toJsonString(plain))
                // ⚠️ 别直接 ((Number) distance):距离元数据万一是字符串,
                //    这个强转会抛 ClassCastException —— 一次检索直接 500。
                //    统一交给 RrfFusion.distanceOf:能转就转,转不了就当没有。
                .distance(RrfFusion.distanceOf(candidate))
                .build();
    }

    /**
     * 把融合结果的前几名描述成一行 —— 「谁排第几、融合分多少、哪几路命中的」。
     *
     * <p>⚠️ <b>这是调 RRF 参数的唯一抓手</b>:光看「命中了几条」是看不出融合有没有起作用的 ——
     * 「两路都命中」(来源里的 {@code +})才是 RRF 真正在做的事。
     *
     * @param fusion 融合结果
     * @param hits   最终选中的块(顺序 = 融合顺序)
     * @return 描述(例:{@code 1) rrf=0.03110 V8+E1 xxx, 2) rrf=0.01639 E1 yyy})
     */
    private static String describe(RrfFusion.Result fusion, List<RagHitVO> hits) {
        StringBuilder sb = new StringBuilder();
        int index = 1;
        for (RagHitVO hit : hits) {
            if (sb.length() > 0) {
                sb.append(", ");
            }
            sb.append(index++)
                    .append(") rrf=").append(String.format("%.5f", fusion.scoreOf(hit.getId())))
                    .append(' ').append(fusion.sourceOf(hit.getId()))
                    .append(' ').append(abbreviate(hit.getContent()));
        }
        return sb.toString();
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
