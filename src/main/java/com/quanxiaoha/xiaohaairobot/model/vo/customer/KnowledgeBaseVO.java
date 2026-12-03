package com.quanxiaoha.xiaohaairobot.model.vo.customer;

import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

/**
 * 知识库 —— 给前端下拉框用的选项。
 *
 * <p>⚠️ <b>前端不要硬编码知识库 ID</b>(「1 是星球、2 是商城」这种):
 * 选项从 {@code GET /customer-service/knowledge-base/list} 拿,
 * 库里加一行知识库,前端不用改代码。
 */
@Data
@AllArgsConstructor
@NoArgsConstructor
@Builder
public class KnowledgeBaseVO {

    /** 知识库 ID(请求时原样带回) */
    private Long id;

    /** 知识库编码(稳定标识,给程序用) */
    private String code;

    /** 知识库名称(展示给用户看) */
    private String name;

    /** 一句话说明 */
    private String description;

    /** 是不是默认知识库(请求没带知识库 ID 时落到它名下) */
    private Boolean defaultKb;
}
