package com.quanxiaoha.xiaohaairobot.domain.dos;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

import java.time.Instant;

/**
 * 知识库 DO —— 对应表 {@code t_ai_cs_knowledge_base}。
 *
 * <p>⚠️ <b>这张表是「知识库」的登记表</b>:AI 客服的问答文件都挂在某一个知识库下
 * ({@code t_ai_customer_service_md_storage.kb_id}、
 * {@code t_ai_customer_service_file_storage.kb_id} 两列都有外键指过来),
 * 检索时按它隔离(问星球的只查星球的文件,不会把商城的退款政策串进来)。
 *
 * <p>⚠️ <b>{@code code = 'default'} 那行是「默认知识库」</b>:请求里没带知识库 ID 时,
 * 上传的文件落到它名下(见 {@code KnowledgeBaseService#resolveKbId})。
 * 前端下拉框里的选项也来自这张表 —— <b>不要在前端硬编码 1 / 2</b>:
 * 库里加一行知识库,前端不用改代码。
 *
 * <p>⚠️ <b>时间字段用 {@link Instant} 而不是 {@code LocalDateTime}</b>:列是
 * {@code timestamptz}(带时区),pgjdbc 拒绝把它转成 {@code LocalDateTime}。理由同
 * {@link AiCustomerServiceMdStorageDO}。
 */
@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
@TableName("t_ai_cs_knowledge_base")
public class AiCsKnowledgeBaseDO {

    /** 主键,数据库自增 */
    @TableId(type = IdType.AUTO)
    private Long id;

    /**
     * 知识库编码 —— 机器可读的稳定标识。
     *
     * <p>⚠️ <b>{@code default} 是有含义的</b>:那一行是「默认知识库」,
     * 请求没带知识库 ID 时落到它名下。别拿它当普通编码用。
     */
    private String code;

    /** 知识库名称(展示给用户看,比如「星球客服知识库」) */
    private String name;

    /** 一句话说明(可空) */
    private String description;

    /**
     * 这个知识库用哪个向量模型。
     *
     * <p>⚠️ <b>目前没被代码用</b>:切分和向量化用的是全局配置
     * ({@code app.customer-service.embedding.model})。这一列是为将来
     * 「不同知识库用不同 embedding 模型」留的位置 —— 混用不同模型的向量,
     * 余弦距离没有可比性,检索结果会乱。
     */
    private String embeddingModel;

    /** 是否启用:停用的知识库不出现在前端下拉框里 */
    private Boolean enabled;

    /** 创建时间(数据库默认值 CURRENT_TIMESTAMP) */
    private Instant createTime;

    /** 更新时间(数据库默认值 CURRENT_TIMESTAMP + 触发器自动维护) */
    private Instant updateTime;
}
