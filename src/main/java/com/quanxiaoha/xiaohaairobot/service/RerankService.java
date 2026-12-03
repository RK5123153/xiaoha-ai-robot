package com.quanxiaoha.xiaohaairobot.service;

import org.springframework.ai.document.Document;

import java.util.List;

/**
 * Rerank 重排序(Cross-Encoder 精排)—— 给<b>已经召回</b>的候选块重新排一遍名次。
 *
 * <p><b>它补的是召回之后的那一刀</b>:向量 / 关键词召回只保证「这几条沾边」,
 * 「哪一条最能回答这个问题」得让模型把问题和候选正文<b>放在一起</b>看一遍才知道。
 *
 * <p>⚠️ <b>它是可选的、锦上添花的一步</b>:接口挂了 / 余额不足 / 候选只有一条,
 * 一律<b>原样返回</b>候选顺序(见 {@code RerankServiceImpl})——
 * 检索链路绝不能因为「精排失败」而整条断掉。
 */
public interface RerankService {

    /**
     * 对候选块按「与问题的相关性」重新排序。
     *
     * @param question   用户的问句(精排就是拿它跟候选块比相关性)
     * @param candidates 候选块(RRF 融合后的顺序)
     * @return 重排后的块(最相关的在前);<b>失败 / 关掉开关 / 候选不足两条时,原样返回入参</b>
     */
    List<Document> rerank(String question, List<Document> candidates);
}
