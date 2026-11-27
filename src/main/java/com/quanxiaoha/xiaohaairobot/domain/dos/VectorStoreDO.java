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
 * 向量 DO —— 对应表 {@code t_vector_store}(RAG 的核心)。
 *
 * <p>一个切片一条记录:正文(切出来的块)、附加信息(文件名/章节)、向量本身。
 *
 * <p>⚠️ <b>{@code embedding} 列是 {@code vector(N)},Java 侧不直接映射</b>:
 * pgvector 没有对应的 JDBC 类型,项目里也没引 pgvector 的 Java 驱动。
 * 这里的 {@link #embedding} 是<b>向量的字面量形式</b>({@code [0.1,0.2,...]}),
 * 写库时用 {@code CAST(? AS vector)} 转,读的时候也不读它。
 *
 * <p>⚠️ <b>{@code metadata} 是 {@code jsonb}</b>,Java 侧用 String 存 JSON 文本
 * (写库时 {@code ?::jsonb},读库时 {@code metadata::text})。
 */
@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
@TableName("t_vector_store")
public class VectorStoreDO {

    /** 主键,UUID(数据库默认 gen_random_uuid()) */
    @TableId(type = IdType.INPUT)
    private String id;

    /** 所属的问答文件 ID(外键 → t_ai_customer_service_md_storage.id,级联删除) */
    private Long mdStorageId;

    /** 该切片在原文中的序号,从 0 开始 */
    private Integer chunkIndex;

    /** 切片后的文本 */
    private String content;

    /** 附加信息(JSON 文本):文件名 / 章节 / 切片位置等 */
    private String metadata;

    /** 向量字面量(比如 {@code [0.1,-0.2,...]})—— 写库时 CAST 成 vector */
    private String embedding;

    /** 生成这个向量的模型 */
    private String embeddingModel;

    /** 该切片的 token 数(估算值) */
    private Integer tokenCount;

    /** 创建时间(数据库默认值 CURRENT_TIMESTAMP) */
    private Instant createTime;
}
