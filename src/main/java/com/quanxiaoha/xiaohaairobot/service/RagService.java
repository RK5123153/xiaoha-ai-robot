package com.quanxiaoha.xiaohaairobot.service;

import com.quanxiaoha.xiaohaairobot.config.CustomerServiceProperties;
import com.quanxiaoha.xiaohaairobot.domain.mapper.VectorStoreMapper;
import com.quanxiaoha.xiaohaairobot.model.vo.customer.RagHitVO;
import com.quanxiaoha.xiaohaairobot.support.EmbeddingClient;
import com.quanxiaoha.xiaohaairobot.support.EmbeddingClient.EmbeddingException;
import lombok.extern.slf4j.Slf4j;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

import java.util.List;

/**
 * RAG 检索 —— 把用户的问题变成向量,去 {@code t_vector_store} 里找最像的几块。
 *
 * <p>检索链路:问题 → embedding → 余弦距离排序 → top-k。
 */
@Service
@Slf4j
public class RagService {

    private static final Logger log = LoggerFactory.getLogger(RagService.class);

    /** 向量 Mapper */
    private final VectorStoreMapper vectorMapper;

    /** 向量化客户端 */
    private final EmbeddingClient embeddingClient;

    /** 检索条数(默认) */
    private final int defaultTopK;

    /** 余弦距离阈值:超过它的命中直接丢掉 */
    private final double maxDistance;

    public RagService(VectorStoreMapper vectorMapper,
                      EmbeddingClient embeddingClient,
                      CustomerServiceProperties properties) {
        this.vectorMapper = vectorMapper;
        this.embeddingClient = embeddingClient;
        this.defaultTopK = properties.getVectorize().getTopK();
        this.maxDistance = properties.getVectorize().getMaxDistance();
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

        List<float[]> vectors;
        try {
            // ⚠️ 用 embedQuery:这是「用户查询」,不是入库文档,厂商的编码方式不一样
            vectors = embeddingClient.embedQuery(question);
        } catch (EmbeddingException e) {
            // ⚠️ 检索失败<b>不能</b>让整个对话失败:没有知识库也能聊天,
            //    只是答不了知识库里的内容。记一条 WARN 就走「无知识」的路子。
            log.warn("[rag] 问题向量化失败,按「没查到知识」处理: {}", e.getMessage());
            return List.of();
        }
        if (vectors.isEmpty()) {
            return List.of();
        }

        String literal = MdVectorizeService.toVectorLiteral(vectors.get(0));
        List<RagHitVO> raw = vectorMapper.search(literal, kbId, limit);

        // ⚠️ <b>按距离阈值过滤掉不相关的</b>:向量检索永远会返回 top-k,
        //    哪怕一条都不相关。不相关的块喂给模型,它会拿它当依据编答案 ——
        //    那种带「据知识库」样子的胡话,比老实说「没查到」危险得多。
        List<RagHitVO> hits = raw.stream()
                .filter(hit -> hit.getDistance() != null && hit.getDistance() <= maxDistance)
                .toList();
        log.info("[rag] 检索「{}」命中 {} 条(阈值前 {} 条,最近距离 {})", abbreviate(question), hits.size(),
                raw.size(), hits.isEmpty() ? "-" : String.format("%.4f", hits.get(0).getDistance()));
        return hits;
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
