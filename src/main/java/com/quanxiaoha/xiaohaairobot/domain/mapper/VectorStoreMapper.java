package com.quanxiaoha.xiaohaairobot.domain.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.quanxiaoha.xiaohaairobot.domain.dos.VectorStoreDO;
import com.quanxiaoha.xiaohaairobot.model.vo.customer.RagHitVO;
import org.apache.ibatis.annotations.Delete;
import org.apache.ibatis.annotations.Insert;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;

import java.util.List;

/**
 * 向量 Mapper —— 对应表 {@code t_vector_store}。
 */
public interface VectorStoreMapper extends BaseMapper<VectorStoreDO> {

    /**
     * <b>批量</b>写入一个文件的所有切片 —— 一条 SQL 插完,不是一条条循环。
     *
     * <p>⚠️ <b>用「一个 JSON 参数 + jsonb_array_elements」而不是 {@code <foreach>}</b>:
     * <ul>
     *   <li>注解里的 {@code <script>} + {@code <foreach>} 是出了名的坑 ——
     *       MyBatis 只有在字符串<b>正好</b>以 {@code <script>} 开头时才走 XML 解析,
     *       格式一改就退化成普通 SQL,{@code <foreach>} 被当字面量拼进去 ——
     *       <b>不报错,只是少插了数据</b>(见 {@code ChatMessageMapper#deleteByIdsInChat} 的注释)。</li>
     *   <li>JSON 参数走的是普通占位符,没有这个问题;而且一条语句搞定,天然是原子的。</li>
     * </ul>
     *
     * <p>SQL 形如:
     * <pre>
     * INSERT INTO t_vector_store (...)
     * SELECT ?, (j-&gt;&gt;'chunkIndex')::int, j-&gt;&gt;'content', (j-&gt;&gt;'metadata')::jsonb,
     *        (j-&gt;&gt;'embedding')::vector, ?, (j-&gt;&gt;'tokenCount')::int
     *   FROM jsonb_array_elements(CAST(? AS jsonb)) AS j
     * </pre>
     *
     * @param mdStorageId   所属文件 ID
     * @param embeddingModel 向量模型
     * @param payload       JSON 数组文本,每个元素形如
     *                      {@code {"chunkIndex":0,"content":"…","metadata":{…},"embedding":"[0.1,…]","tokenCount":18}}
     * @return 插入的行数
     */
    @Insert("""
            INSERT INTO t_vector_store
                (md_storage_id, chunk_index, content, metadata, embedding, embedding_model, token_count)
            SELECT #{mdStorageId},
                   (j ->> 'chunkIndex')::int,
                   j ->> 'content',
                   (j ->> 'metadata')::jsonb,
                   (j ->> 'embedding')::vector,
                   #{embeddingModel},
                   (j ->> 'tokenCount')::int
              FROM jsonb_array_elements(CAST(#{payload} AS jsonb)) AS j
            """)
    int insertBatch(@Param("mdStorageId") long mdStorageId,
                    @Param("embeddingModel") String embeddingModel,
                    @Param("payload") String payload);

    /**
     * 向量检索 top-k —— 按余弦距离({@code <=>})从近到远排。
     *
     * <p>⚠️ <b>{@code <=>} 是余弦距离,越小越像</b>(0 = 完全相同)。
     * pgvector 0.8.x 还支持内积({@code <#>})和欧氏距离({@code <->>}),
     * 但向量没归一化的话,内积排序会偏向长文本 —— 这里统一用余弦距离。
     *
     * <p>⚠️ <b>只检索「已完成」的文件</b>({@code m.status = 2}):还在处理中/失败的文件
     * 向量是残缺的(切了一半、或者一条都没插),放进来只会检索到不完整的答案。
     *
     * @param queryVector 查询向量(字面量形式)
     * @param kbId        知识库 ID;null = 不按知识库过滤
     * @param topK        取几条
     * @return 命中列表(最近的在前)
     */
    @Select("""
            WITH q AS (SELECT CAST(#{queryVector} AS vector) AS vec)
            SELECT v.id::text                AS id,
                   v.md_storage_id           AS mdStorageId,
                   v.chunk_index             AS chunkIndex,
                   v.content                 AS content,
                   v.metadata::text          AS metadata,
                   v.embedding <=> q.vec     AS distance,
                   m.original_file_name      AS originalFileName
              FROM t_vector_store v
              JOIN t_ai_customer_service_md_storage m
                ON m.id = v.md_storage_id AND m.deleted = false
             CROSS JOIN q
             WHERE m.status = 2
               AND (CAST(#{kbId} AS bigint) IS NULL OR m.kb_id = CAST(#{kbId} AS bigint) OR m.kb_id IS NULL)
             ORDER BY v.embedding <=> q.vec
             LIMIT #{topK}
            """)
    List<RagHitVO> search(@Param("queryVector") String queryVector,
                           @Param("kbId") Long kbId,
                           @Param("topK") int topK);

    /**
     * 删掉某个文件下的全部向量。
     *
     * <p>⚠️ <b>正常用不到</b>:表上有 {@code fk_vector_store_md} 外键({@code ON DELETE CASCADE}),
     * 删文件时向量会自动跟着清掉。这个方法是给「只清向量、留文件」用的(比如换 embedding 模型要重建)。
     *
     * @param mdStorageId 文件 ID
     * @return 删掉的行数
     */
    @Delete("DELETE FROM t_vector_store WHERE md_storage_id = #{mdStorageId}")
    int deleteByMdStorageId(@Param("mdStorageId") long mdStorageId);
}
