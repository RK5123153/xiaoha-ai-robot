package com.quanxiaoha.xiaohaairobot.support;

import org.springframework.ai.document.Document;
import org.springframework.ai.embedding.BatchingStrategy;

import java.util.ArrayList;
import java.util.List;

/**
 * 「单请求最多 N 条」的批处理策略 —— Spring AI 的 {@link BatchingStrategy} 扩展点。
 *
 * <p>⚠️ <b>为什么需要它</b>:框架自带的 {@code TokenCountBatchingStrategy} 按 <b>token 数</b>分批,
 * 但厂商卡的是<b>条数</b>:阿里云百炼 {@code text-embedding-v3} 实测单请求最多 10 条,
 * 11 条直接返回 HTTP 400({@code batch size is invalid, it should not be larger than 10})——
 * 整个请求失败,一条向量都拿不到,那份知识库文件就直接标成「失败」了。
 *
 * <p>⚠️ <b>超限时是「切成几批」而不是「报错」</b>:调用方(切块 → 向量化那条链路)
 * 不知道各厂商的上限是几,配错了也不该让整份文件失败。
 *
 * <p>⚠️ <b>框架默认实现是「一个请求发全部」</b>({@code EmbeddingModel#embed(List)}),
 * 所以每个客户端都得显式走这个策略,不能图省事直接调默认方法。
 */
public class MaxItemsBatchingStrategy implements BatchingStrategy {

    /** 单请求最多几条 */
    private final int maxItems;

    /**
     * @param maxItems 单请求最多几条(小于 1 按 1 算)
     */
    public MaxItemsBatchingStrategy(int maxItems) {
        this.maxItems = Math.max(1, maxItems);
    }

    @Override
    public List<List<Document>> batch(List<Document> documents) {
        List<List<Document>> batches = new ArrayList<>();
        if (documents == null || documents.isEmpty()) {
            return batches;
        }
        for (int from = 0; from < documents.size(); from += maxItems) {
            int to = Math.min(documents.size(), from + maxItems);
            batches.add(new ArrayList<>(documents.subList(from, to)));
        }
        return batches;
    }

    /** 单请求最多几条 */
    public int maxItems() {
        return maxItems;
    }
}
