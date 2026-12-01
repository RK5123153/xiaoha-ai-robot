package com.quanxiaoha.xiaohaairobot.domain.mapper;

import com.quanxiaoha.xiaohaairobot.model.vo.customer.MdFileVO;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;

import java.time.LocalDate;
import java.util.List;

/**
 * 文件管理列表的 Mapper —— <b>把「知识库文件」和「还没合并完的上传会话」列成一张表</b>。
 *
 * <p>⚠️ <b>为什么列表里要混着两种行</b>:
 * 大文件是分片传上来的,传到一半断网/关页面,就会留下一条「上传中」的上传会话 ——
 * 它<b>还没进知识库</b>(知识库里查不到),但它<b>实打实占着磁盘</b>(分片文件还在),
 * 还占着唯一索引 {@code uk_file_storage_active_md5} 的坑位(同一份文件在过期前传不上去)。
 * 用户在列表里<b>看不见</b>它,就只能干等 24 小时过期 —— 删掉它才干净。
 * 所以列表得把它列出来,标成「上传中」,并且允许删。
 *
 * <p>⚠️ <b>状态码在 SQL 里就换算成列表专用的一套</b>(见 {@code FileListStatusEnum}):
 * 知识库文件的状态码是 0-3(待处理/向量化中/已完成/失败),这里 +1 变成 1-4;
 * 上传会话的状态码 0(上传中)保持 0,其余(这里只可能是失败)变成 4。
 * 前端只认这一套,不用管这行到底是哪种表来的。
 *
 * <p>⚠️ <b>翻页是对「合并后的结果」翻的</b>:两种行在同一个子查询里 UNION ALL,
 * 外面统一 ORDER BY + LIMIT/OFFSET —— 分页条上的「共 N 条」和翻到的内容才对得上。
 * (分成两条 SQL 各翻各的再拼,总数和页内容永远对不上。)
 */
public interface CustomerServiceFileListMapper {

    /**
     * 列文件(知识库文件 + 没合并完的上传会话)。
     *
     * <p>⚠️ <b>过滤条件对两个分支必须一模一样</b>:少一个条件就会出现
     * 「翻页条说有 30 条,翻到底只有 8 条」。
     *
     * <p>⚠️ <b>可空参数用 {@code CAST(... AS x) IS NULL OR ...} 这个写法</b>:
     * MyBatis 给 null 参数发的是「类型未定」,PostgreSQL 靠 CAST 推出类型 ——
     * 没有 CAST 的话 PG 报 "could not determine data type of parameter"。
     *
     * @param kbId     知识库 ID;null = 不按知识库过滤
     * @param status   处理状态(列表状态码);null = 不按状态过滤
     * @param fileName 文件名(子串,大小写不敏感);null = 不过滤
     * @param startDate 创建时间起点(含);null = 不限
     * @param endDate   创建时间终点(含当天);null = 不限
     * @param limit    每页多少条
     * @param offset   跳过多少条
     * @return 一页文件(两种行混着,靠 {@code recordType} 区分)
     */
    @Select("""
            SELECT * FROM (
                SELECT 'file'::text                            AS record_type,
                       id,
                       original_file_name,
                       new_file_name,
                       file_path,
                       file_size,
                       file_hash,
                       file_md5,
                       -- ⚠️ 知识库文件的状态码(0待处理/1向量化中/2已完成/3失败)→ 列表状态码(+1)
                       (status + 1)::int                       AS status,
                       remark,
                       chunk_count,
                       vector_count,
                       error_msg,
                       embedding_model,
                       kb_id,
                       create_time,
                       update_time,
                       NULL::varchar(64)                       AS upload_id,
                       NULL::int                              AS uploaded_chunks,
                       NULL::int                              AS total_chunks,
                       NULL::timestamptz                      AS expire_time
                  FROM t_ai_customer_service_md_storage
                 WHERE deleted = false
                   AND (CAST(#{kbId} AS bigint) IS NULL OR kb_id = CAST(#{kbId} AS bigint))
                   AND (CAST(#{status} AS int) IS NULL OR status + 1 = CAST(#{status} AS int))
                   AND (CAST(#{fileName} AS text) IS NULL
                        OR strpos(lower(original_file_name), lower(#{fileName})) > 0)
                   AND (CAST(#{startDate} AS date) IS NULL
                        OR create_time >= CAST(#{startDate} AS date))
                   AND (CAST(#{endDate} AS date) IS NULL
                        OR create_time < CAST(#{endDate} AS date) + INTERVAL '1 day')
                UNION ALL
                SELECT 'upload'::text                          AS record_type,
                       id,
                       file_name,
                       NULL::varchar(160)                     AS new_file_name,
                       NULL::varchar(500)                     AS file_path,
                       file_size,
                       NULL::varchar(64)                      AS file_hash,
                       file_md5,
                       -- ⚠️ 上传会话的状态码:0上传中 → 0;其余(这里只可能是失败)→ 4
                       (CASE status WHEN 0 THEN 0 ELSE 4 END)::int AS status,
                       remark,
                       NULL::int                             AS chunk_count,
                       NULL::int                             AS vector_count,
                       error_msg,
                       NULL::varchar(64)                      AS embedding_model,
                       kb_id,
                       create_time,
                       update_time,
                       upload_id,
                       uploaded_chunks,
                       total_chunks,
                       expire_time
                  FROM t_ai_customer_service_file_storage
                 WHERE deleted = false
                   -- ⚠️ 只列「还没合并进知识库」的会话:合并过的会话,知识库文件那行已经代表它了,
                   --    再列一遍就是同一个文件出现两行
                   AND md_storage_id IS NULL
                   -- ⚠️ 只列「上传中」和「失败」:其余状态的会话都已合并
                   AND status IN (0, 4)
                   AND (CAST(#{kbId} AS bigint) IS NULL OR kb_id = CAST(#{kbId} AS bigint))
                   AND (CAST(#{status} AS int) IS NULL
                        OR (CASE status WHEN 0 THEN 0 ELSE 4 END) = CAST(#{status} AS int))
                   AND (CAST(#{fileName} AS text) IS NULL
                        OR strpos(lower(file_name), lower(#{fileName})) > 0)
                   AND (CAST(#{startDate} AS date) IS NULL
                        OR create_time >= CAST(#{startDate} AS date))
                   AND (CAST(#{endDate} AS date) IS NULL
                        OR create_time < CAST(#{endDate} AS date) + INTERVAL '1 day')
            ) t
            ORDER BY create_time DESC, record_type ASC, id DESC
            LIMIT #{limit} OFFSET #{offset}
            """)
    List<MdFileVO> listFiles(@Param("kbId") Long kbId,
                              @Param("status") Integer status,
                              @Param("fileName") String fileName,
                              @Param("startDate") LocalDate startDate,
                              @Param("endDate") LocalDate endDate,
                              @Param("limit") int limit,
                              @Param("offset") long offset);

    /**
     * 数一下文件总数 —— 列表分页要拿总数。
     *
     * <p>⚠️ <b>过滤条件必须和 {@link #listFiles} 一字不差</b>:
     *    两边少一个条件,分页条上的总数就会对不上(前端会以为还有下一页)。
     *
     * @param kbId     知识库 ID;null = 不按知识库过滤
     * @param status   处理状态(列表状态码);null = 不按状态过滤
     * @param fileName 文件名(子串,大小写不敏感);null = 不过滤
     * @param startDate 创建时间起点(含);null = 不限
     * @param endDate   创建时间终点(含当天);null = 不限
     * @return 总条数
     */
    @Select("""
            SELECT count(*) FROM (
                SELECT id
                  FROM t_ai_customer_service_md_storage
                 WHERE deleted = false
                   AND (CAST(#{kbId} AS bigint) IS NULL OR kb_id = CAST(#{kbId} AS bigint))
                   AND (CAST(#{status} AS int) IS NULL OR status + 1 = CAST(#{status} AS int))
                   AND (CAST(#{fileName} AS text) IS NULL
                        OR strpos(lower(original_file_name), lower(#{fileName})) > 0)
                   AND (CAST(#{startDate} AS date) IS NULL
                        OR create_time >= CAST(#{startDate} AS date))
                   AND (CAST(#{endDate} AS date) IS NULL
                        OR create_time < CAST(#{endDate} AS date) + INTERVAL '1 day')
                UNION ALL
                SELECT id
                  FROM t_ai_customer_service_file_storage
                 WHERE deleted = false
                   AND md_storage_id IS NULL
                   AND status IN (0, 4)
                   AND (CAST(#{kbId} AS bigint) IS NULL OR kb_id = CAST(#{kbId} AS bigint))
                   AND (CAST(#{status} AS int) IS NULL
                        OR (CASE status WHEN 0 THEN 0 ELSE 4 END) = CAST(#{status} AS int))
                   AND (CAST(#{fileName} AS text) IS NULL
                        OR strpos(lower(file_name), lower(#{fileName})) > 0)
                   AND (CAST(#{startDate} AS date) IS NULL
                        OR create_time >= CAST(#{startDate} AS date))
                   AND (CAST(#{endDate} AS date) IS NULL
                        OR create_time < CAST(#{endDate} AS date) + INTERVAL '1 day')
            ) t
            """)
    long countFiles(@Param("kbId") Long kbId,
                    @Param("status") Integer status,
                    @Param("fileName") String fileName,
                    @Param("startDate") LocalDate startDate,
                    @Param("endDate") LocalDate endDate);
}
