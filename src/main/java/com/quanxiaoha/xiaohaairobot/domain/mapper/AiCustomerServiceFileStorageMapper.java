package com.quanxiaoha.xiaohaairobot.domain.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.quanxiaoha.xiaohaairobot.domain.dos.AiCustomerServiceFileStorageDO;
import com.quanxiaoha.xiaohaairobot.enums.AiCustomerServiceFileStatusEnum;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;
import org.apache.ibatis.annotations.Update;

import java.util.List;

/**
 * 文件上传会话 Mapper —— 对应表 {@code t_ai_customer_service_file_storage}。
 *
 * <p>继承 {@link BaseMapper} 拿通用的 insert / selectById / updateById / deleteById,
 * 下面那些是这张表特有的查询(按 MD5 找活跃会话等)。
 */
public interface AiCustomerServiceFileStorageMapper extends BaseMapper<AiCustomerServiceFileStorageDO> {

    /** 状态常量:上传中 */
    int STATUS_UPLOADING = AiCustomerServiceFileStatusEnum.UPLOADING.getCode();
    /** 状态常量:上传成功,待处理 */
    int STATUS_PENDING = AiCustomerServiceFileStatusEnum.PENDING.getCode();
    /** 状态常量:向量化中 */
    int STATUS_VECTORIZING = AiCustomerServiceFileStatusEnum.VECTORIZING.getCode();
    /** 状态常量:已完成 */
    int STATUS_COMPLETED = AiCustomerServiceFileStatusEnum.COMPLETED.getCode();
    /** 状态常量:失败 */
    int STATUS_FAILED = AiCustomerServiceFileStatusEnum.FAILED.getCode();

    /**
     * 按「文件 MD5 + 知识库」找<b>活跃</b>的上传会话 —— 断点续传用。
     *
     * <p>⚠️ <b>「活跃」= 状态是「上传中」或「待处理」</b>(码值 0 / 1):
     * 表上的唯一索引 {@code uk_file_storage_active_md5} 就是按这两个状态建的 ——
     * 同一个 (MD5, 知识库) 同时只能有一条活跃会话,前端重复点「上传」也开不出第二条。
     * 已完成 / 已失败的会话不算:那是历史,不该再让人接着传。
     *
     * <p>⚠️ <b>知识库要精确对上</b>:用 {@code COALESCE(kb_id, 0) = COALESCE(#{kbId}, 0)}
     * 而不是「kb_id 为空也算命中」—— 传到 A 知识库的会话,不能被 B 知识库接着传
     * (否则文件会挂到错的知识库下)。{@code COALESCE} 这写法是照着唯一索引的
     * {@code (file_md5, COALESCE(kb_id, 0))} 写的:null = 默认知识库 = 0。
     *
     * <p>⚠️ <b>过期的会话不算</b>({@code expire_time > now()}):会话过期后磁盘上的分片
     * 迟早会被清理任务回收,前端拿着一个分片已经没了的会话去续传,传到最后一步才炸。
     * 宁可让它当成「没传过」从头来。
     *
     * @param fileMd5 文件 MD5(小写十六进制)
     * @param kbId    知识库 ID;null = 默认知识库
     * @return 活跃会话;没有返回 null
     */
    @Select("""
            SELECT * FROM t_ai_customer_service_file_storage
             WHERE file_md5 = #{fileMd5}
               AND deleted = false
               AND status IN (0, 1)
               AND expire_time > now()
               AND COALESCE(kb_id, 0) = COALESCE(CAST(#{kbId} AS bigint), 0)
             ORDER BY id DESC
             LIMIT 1
            """)
    AiCustomerServiceFileStorageDO selectActiveByMd5(@Param("fileMd5") String fileMd5,
                                                      @Param("kbId") Long kbId);

    /**
     * 按文件 MD5 列出<b>全部</b>会话(不管什么状态)—— 排查问题 / 清理时用。
     *
     * <p>⚠️ 正常的「文件检查」流程用不上它({@link #selectActiveByMd5} 就够了),
     * 这里留着是因为「这个 MD5 历史上传过几次」是排查重复文件时最常问的问题。
     *
     * @param fileMd5 文件 MD5
     * @return 会话列表(新的在前)
     */
    @Select("""
            SELECT * FROM t_ai_customer_service_file_storage
             WHERE file_md5 = #{fileMd5}
               AND deleted = false
             ORDER BY id DESC
            """)
    List<AiCustomerServiceFileStorageDO> selectListByMd5(@Param("fileMd5") String fileMd5);

    /**
     * 刷新「已传分片数」—— 按分片表里**实际有几片**算,不是自己 +1。
     *
     * <p>⚠️ <b>为什么不能自己 +1</b>:分片是<b>并行</b>上传的,两个请求同时读到
     * 「已传 3 片」,各自 +1 写成 4 —— 实际是 5 片,计数永远追不上真实进度,
     * 前端会一直以为还有片没传(反复重传)。
     *
     * <p>⚠️ <b>子查询在同一条 UPDATE 里</b>:读一次、算一次、写一次,中间没有别的会话能插进来 ——
     * 「读-改-写」分成两条语句的话,并发下还是会丢计数。
     *
     * @param fileId 上传会话 ID
     * @return 影响行数
     */
    @Update("""
            UPDATE t_ai_customer_service_file_storage
               SET uploaded_chunks = (SELECT count(*) FROM t_file_chunk_info WHERE file_id = #{fileId}),
                   update_time = now()
             WHERE id = #{fileId}
            """)
    int refreshUploadedChunks(@Param("fileId") long fileId);

    /**
     * 合并完成 —— 记下合并后的文件路径、知识库文件 ID,并推进状态。
     *
     * <p>⚠️ <b>状态推进到「已完成」而不是留在「上传中」</b>:合并之后这个会话就结束了 ——
     * 留着「上传中」的话,「文件检查」接口还会把它当成可续传的会话返回,
     * 前端拿着一个「分片都齐了」的会话去续传,会白传一遍。
     *
     * @param fileId      上传会话 ID
     * @param mdStorageId 合并后登记进知识库的文件 ID
     * @param filePath    合并后的文件路径(相对知识库存储根目录)
     * @param status      新状态(已完成)
     * @return 影响行数
     */
    @Update("""
            UPDATE t_ai_customer_service_file_storage
               SET md_storage_id = #{mdStorageId},
                   file_path = #{filePath},
                   status = #{status},
                   error_msg = NULL,
                   update_time = now()
             WHERE id = #{fileId}
            """)
    int markMerged(@Param("fileId") long fileId,
                   @Param("mdStorageId") long mdStorageId,
                   @Param("filePath") String filePath,
                   @Param("status") int status);

    /**
     * 标记失败 —— 记下原因,前端能看到「为什么没成功」。
     *
     * @param fileId   上传会话 ID
     * @param status   状态码(失败)
     * @param errorMsg 失败原因(调用方负责截到列宽以内)
     * @return 影响行数
     */
    @Update("""
            UPDATE t_ai_customer_service_file_storage
               SET status = #{status}, error_msg = #{errorMsg}, update_time = now()
             WHERE id = #{fileId}
            """)
    int markFailed(@Param("fileId") long fileId,
                   @Param("status") int status,
                   @Param("errorMsg") String errorMsg);

    /**
     * 找出过期的上传会话 —— 清理任务用。
     *
     * <p>⚠️ <b>只挑「上传中」「待处理」两种</b>:这两种才占着
     * {@code uk_file_storage_active_md5} 这个唯一索引(同一个 (内容, 知识库) 只能有一条)。
     * 已完成 / 已失败的会话不占位,留着也只是历史记录。
     *
     * <p>⚠️ <b>带 LIMIT</b>:一次别扫太多 —— 一轮扫几千条会把磁盘 IO 打满。
     * 剩下的下一轮再扫(过期时间是递增的,不会漏)。
     *
     * @param limit 一轮最多取几个
     * @return 过期的会话
     */
    @Select("""
            SELECT * FROM t_ai_customer_service_file_storage
             WHERE status IN (0, 1)
               AND deleted = false
               AND expire_time < now()
             ORDER BY expire_time
             LIMIT #{limit}
            """)
    List<AiCustomerServiceFileStorageDO> selectExpired(@Param("limit") int limit);

    /**
     * 列出还「活着」的上传会话的 upload_id —— 清理任务的「孤儿目录扫描」用。
     *
     * <p>⚠️ <b>「活着」= 没过期、还在流程里</b>(状态是「上传中 / 待处理」)。
     * 磁盘上那些不在这个名单里的分片目录,就是没人要的孤儿 ——
     * 可能是会话行被删了(手工删的、事务回滚了、清理时删行成功但删目录失败)。
     *
     * <p>⚠️ <b>走的是 {@code idx_file_storage_expire} 这个部分索引</b>:
     * 它的过滤条件正好是 {@code status IN (0,1) AND deleted = false},
     * 这里再加上 {@code expire_time > now()},正好在索引里取一段,不用全表扫。
     *
     * @return 还活着的会话 ID
     */
    @Select("""
            SELECT upload_id FROM t_ai_customer_service_file_storage
             WHERE status IN (0, 1)
               AND deleted = false
               AND expire_time > now()
            """)
    List<String> selectLiveUploadIds();

    /**
     * 把会话的过期时间往后推 —— 每次传片都推一次。
     *
     * <p>⚠️ <b>正在传的东西不该被过期清理掉</b>:用户切好片排队等着传,
     * 中途离开电脑两小时,回来发现会话被清了 → 分片白传。
     * 每传一片就续一次命,清理任务只回收「真的不动了」的会话。
     *
     * @param fileId 上传会话 ID
     * @param hours  新的有效期(小时)
     * @return 影响行数
     */
    @Update("""
            UPDATE t_ai_customer_service_file_storage
               SET expire_time = now() + make_interval(hours => #{hours}),
                   update_time = now()
             WHERE id = #{fileId}
            """)
    int extendExpire(@Param("fileId") long fileId, @Param("hours") int hours);
}
