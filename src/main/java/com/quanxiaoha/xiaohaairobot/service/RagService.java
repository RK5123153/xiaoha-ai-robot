package com.quanxiaoha.xiaohaairobot.service;

import com.quanxiaoha.xiaohaairobot.config.CustomerServiceProperties;
import com.quanxiaoha.xiaohaairobot.domain.mapper.AiCustomerServiceMdStorageMapper;
import com.quanxiaoha.xiaohaairobot.model.vo.customer.RagHitVO;
import com.quanxiaoha.xiaohaairobot.utils.JsonUtil;
import lombok.extern.slf4j.Slf4j;
import org.springframework.ai.document.Document;
import org.springframework.ai.document.DocumentMetadata;
import org.springframework.ai.vectorstore.SearchRequest;
import org.springframework.ai.vectorstore.VectorStore;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;

/**
 * RAG 检索 —— 把用户的问题变成向量,去向量库里找最像的几块。
 *
 * <p>检索链路:问题 → 向量库相似度检索(余弦距离 + 阈值)→ 过滤掉「文件已经不在了」的块。
 *
 * <p>⚠️ <b>向量库用 Spring AI 的 {@link VectorStore}(PGvector 实现)</b>,
 * 相似度检索、距离阈值、按主键 upsert 都是它做的,不用自己写 SQL。
 */
@Service
@Slf4j
public class RagService {

    /** 向量库 */
    private final VectorStore vectorStore;

    /** 问答文件 Mapper(过滤「文件还在不在」要用) */
    private final AiCustomerServiceMdStorageMapper mdMapper;

    /** 检索条数(默认) */
    private final int defaultTopK;

    /** 余弦距离阈值:超过它的命中直接丢掉 */
    private final double maxDistance;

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
                      CustomerServiceProperties properties) {
        this.vectorStore = vectorStore;
        this.mdMapper = mdMapper;
        this.defaultTopK = properties.getVectorize().getTopK();
        this.maxDistance = properties.getVectorize().getMaxDistance();
        this.overFetch = 4;
    }

    /**
     * 检索知识库。
     *
     * @param question 用户的问题
     * @param kbId     知识库 ID;null = 不按知识库过滤
     * @param topK     取几条;<=0 用配置的默认值
     * @return 命中列表(最近的在前);检索不到返回空列表
     */
    public List<RagHitVO> search(String question, Long kbId, int topK) {
        if (question == null || question.isBlank()) {
            return List.of();
        }
        int limit = (topK > 0) ? topK : defaultTopK;

        // ⚠️ 相似度阈值 = 1 - 距离阈值:框架的 SearchRequest 用的是「相似度」(0~1),
        //    项目配置的是「余弦距离」(越小越像),换算一下再用。
        //    ⚠️ 必须夹在 [0,1] 里:框架会校验,超了直接抛异常
        //    (配置成「什么都要」时就是 0 —— 距离 ≥ 1 的本来就不相关,不要也罢)。
        double similarity = Math.clamp(1.0D - maxDistance, 0.0D, 1.0D);
        SearchRequest request = SearchRequest.builder()
                .query(question)
                .topK(limit * overFetch)
                .similarityThreshold(similarity)
                .build();

        List<Document> candidates;
        try {
            // ⚠️ 检索失败<b>不能</b>让整个对话失败:没有知识库也能聊天,
            //    只是答不了知识库里的内容。记一条 WARN 就走「无知识」的路子。
            candidates = vectorStore.similaritySearch(request);
        } catch (RuntimeException e) {
            log.warn("[rag] 知识库检索失败,按「没查到知识」处理: {}", e.getMessage());
            return List.of();
        }
        if (candidates.isEmpty()) {
            return List.of();
        }

        // ⚠️ 只留下「文件还在、已完成、知识库对得上」的块 ——
        //    文件的状态在文件表里(可能刚被删掉),向量库自己不知道。
        Set<Long> aliveIds = aliveMdStorageIds(candidates, kbId);

        List<RagHitVO> hits = new ArrayList<>(candidates.size());
        for (Document candidate : candidates) {
            Map<String, Object> metadata = candidate.getMetadata();
            Long mdStorageId = longValue(metadata.get("mdStorageId"));
            if (mdStorageId == null || !aliveIds.contains(mdStorageId)) {
                continue;
            }
            hits.add(toHit(candidate, metadata));
            if (hits.size() >= limit) {
                break;
            }
        }
        log.info("[rag] 检索「{}」命中 {} 条(候选 {} 条,最近距离 {})", abbreviate(question), hits.size(),
                candidates.size(), hits.isEmpty() ? "-" : String.format("%.4f", hits.get(0).getDistance()));
        return hits;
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
                .map(candidate -> longValue(candidate.getMetadata().get("mdStorageId")))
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

    /** 命中块 → 展示用的 VO */
    private static RagHitVO toHit(Document candidate, Map<String, Object> metadata) {
        Map<String, Object> plain = new LinkedHashMap<>(metadata);
        Object distance = plain.remove(DocumentMetadata.DISTANCE.value());
        return RagHitVO.builder()
                .id(candidate.getId())
                .mdStorageId(longValue(metadata.get("mdStorageId")))
                .originalFileName(asString(metadata.get("originalFileName")))
                .chunkIndex(intValue(metadata.get("chunkIndex")))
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
