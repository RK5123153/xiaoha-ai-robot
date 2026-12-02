package com.quanxiaoha.xiaohaairobot.model.vo.customer;

import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

/**
 * RAG 检索命中的一条 —— 向量检索 top-k 的结果。
 *
 * <p>除了向量本身,还带上了来源信息(哪个文件、哪一段),检索结果给模型看的时候要标清楚出处,
 * 前端展示时也要显示「这条答案来自哪个知识库文件」。
 */
@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
public class RagHitVO {

    /** 向量记录 ID(uuid) */
    private String id;

    /** 所属的问答文件 ID */
    private Long mdStorageId;

    /** 原始文件名(展示用) */
    private String originalFileName;

    /** 该切片在原文中的序号 */
    private Integer chunkIndex;

    /**
     * 该切片所属的小节(标题路径,面包屑)—— 比如「常见问题 &gt; 退款政策」。
     *
     * <p>前端展示「这条答案来自哪一节」时用它;只有文件名的话,
     * 用户看到「来自 常见问题.md」根本不知道是哪一条问答。
     */
    private String heading;

    private String content;

    /** 附加信息(JSON 文本):文件名 / 章节等 */
    private String metadata;

    /**
     * 余弦距离 —— <b>越小越像</b>(0 = 完全相同)。
     *
     * <p>一般大于 0.8 就说明匹配度不太行,这时候宁可少给几条也别硬塞给模型 ——
     * 不相关的知识块比没有知识块更糟(模型会拿它编答案)。
     */
    private Double distance;
}
