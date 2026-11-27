package com.quanxiaoha.xiaohaairobot.domain.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.quanxiaoha.xiaohaairobot.domain.dos.AiCustomerServiceMdStorageDO;
import com.quanxiaoha.xiaohaairobot.enums.AiCustomerServiceMdStatusEnum;
import org.apache.ibatis.annotations.Options;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;
import org.apache.ibatis.annotations.Update;

import java.util.List;

/**
 * Markdown 问答文件 Mapper —— 对应表 {@code t_ai_customer_service_md_storage}。
 *
 * <p>继承 {@link BaseMapper} 拿通用的 insert / selectById / updateById / deleteById,
 * 下面那个是这张表特有的查询。
 */
public interface AiCustomerServiceMdStorageMapper extends BaseMapper<AiCustomerServiceMdStorageDO> {

    /**
     * 按内容 SHA-256 查<b>未删除</b>的记录 —— 上传时判重。
     *
     * <p>⚠️ 只看未删除的:软删掉的记录(文件已经删了)不该挡住用户重新上传同一个文件。
     *
     * <p>⚠️ <b>表上没有 {@code file_hash} 的唯一约束</b>(只有普通索引),所以这里只能挡住
     * 「串行上传」这种常见情况;两个请求同时传同一个文件,理论上还是可能各插一行 ——
     * 真要严格去重得给列加 UNIQUE 约束,代价是重复上传直接撞数据库报错(而不是我们自己的提示),
     * 权衡后维持现状。
     *
     * @param fileHash 文件内容的 SHA-256
     * @return 查不到返回 null
     */
    @Select("""
            SELECT * FROM t_ai_customer_service_md_storage
             WHERE file_hash = #{fileHash} AND deleted = false
             ORDER BY id DESC
             LIMIT 1
            """)
    AiCustomerServiceMdStorageDO selectByFileHash(@Param("fileHash") String fileHash);

    /**
     * 领取待处理的任务:把「待处理」的文件改成「向量化中」,返回它们的 ID。
     *
     * <p>⚠️ <b>{@code FOR UPDATE SKIP LOCKED} 是多实例部署的关键</b>:
     * 它让「挑出任务」和「把任务标成处理中」在<b>同一条语句</b>里原子完成。
     * 被别的事务锁住的行直接跳过(<b>而不是等</b>)—— 所以两个实例同时轮询,
     * 不会领到同一条任务。
     *
     * <p>少了它:多实例会重复向量化同一个文件 —— embedding 接口白花钱,
     * 向量表里还会插两份重复的向量,检索结果会出现重复内容。
     *
     * <p>⚠️ <b>用 CTE 包一层</b>是为了同时拿到「改了状态」和「改的是哪些行」:
     * 单纯的 UPDATE 只能返回影响行数,拿不到 ID;而 {@code UPDATE ... RETURNING}
     * 在 MyBatis 里用 {@code @Update} 注解接不住结果集。写成
     * {@code WITH claimed AS (UPDATE ... RETURNING id) SELECT id FROM claimed}
     * 就成了一个纯查询,MyBatis 直接映射。
     *
     * <p>⚠️ <b>{@code @Options(flushCache = TRUE)} 不能省</b>:MyBatis 默认开着
     * <b>一级缓存</b>({@code localCacheScope=SESSION}),同一个 SqlSession 里
     * 「参数完全相同」的第二次查询会直接返回缓存里的结果,<b>SQL 根本不会再执行一次</b>。
     * 而这条 SQL 是<b>会改数据的</b>(CTE 里那个 UPDATE)—— 缓存命中就等于
     * 「以为自己领了任务,其实一行都没改」,同一个文件会被反复领走、反复向量化。
     * {@code flushCache=true} 让它在执行前先清掉本地缓存,保证每次都真的跑一遍 SQL。
     *
     * @param pendingStatus 待处理的码值
     * @param status        领走后要改成的码值(向量化中)
     * @param limit         最多领几个
     * @return 领到的文件 ID
     */
    @Select("""
            WITH claimed AS (
                UPDATE t_ai_customer_service_md_storage
                   SET status = #{status}, update_time = now()
                 WHERE id IN (
                       SELECT id FROM t_ai_customer_service_md_storage
                        WHERE status = #{pendingStatus}
                          AND deleted = false
                        ORDER BY id
                        LIMIT #{limit}
                          FOR UPDATE SKIP LOCKED
                 )
                RETURNING id
            )
            SELECT id FROM claimed
            """)
    @Options(flushCache = Options.FlushCachePolicy.TRUE)
    List<Long> claimPending(@Param("pendingStatus") int pendingStatus,
                            @Param("status") int status,
                            @Param("limit") int limit);

    /**
     * 把「卡住」的任务放回待处理 —— 改了状态但一直没动静的。
     *
     * <p>⚠️ <b>为什么需要它</b>:任务的状态流转是「待处理 → 向量化中 → 已完成/失败」。
     * 如果进程在「向量化中」这一步被杀掉(发版、机器重启、OOM),这一行会<b>永远</b>卡在
     * 「向量化中」:轮询只挑「待处理」的,谁也不会再碰它 —— 文件永远进不了检索,
     * 而前端只看到一句「向量化中」,没人知道它已经卡死了。
     *
     * <p>这里把「更新时间超过 N 分钟还在向量化中」的放回待处理,让它们被重新领走。
     * N 取够大(默认 5 分钟),就不会抢走别的实例正在正常处理的任务。
     *
     * @param pendingStatus    待处理的码值
     * @param vectorizingStatus 向量化中的码值
     * @param staleSeconds     卡住多久算超时(秒)
     * @return 放回去的行数
     */
    @Update("""
            UPDATE t_ai_customer_service_md_storage
               SET status = #{pendingStatus}, update_time = now()
             WHERE status = #{vectorizingStatus}
               AND deleted = false
               AND update_time < now() - make_interval(secs => #{staleSeconds})
            """)
    int resetStaleTasks(@Param("pendingStatus") int pendingStatus,
                        @Param("vectorizingStatus") int vectorizingStatus,
                        @Param("staleSeconds") long staleSeconds);

    /**
     * 标记向量化完成 —— 回写切片数、向量数和用的模型。
     *
     * @param mdStorageId    文件 ID
     * @param status         状态码(已完成)
     * @param chunkCount     切片数
     * @param vectorCount    向量数
     * @param embeddingModel 用的 embedding 模型
     * @return 影响行数
     */
    @Update("""
            UPDATE t_ai_customer_service_md_storage
               SET status = #{status},
                   chunk_count = #{chunkCount},
                   vector_count = #{vectorCount},
                   embedding_model = #{embeddingModel},
                   error_msg = NULL,
                   update_time = now()
             WHERE id = #{mdStorageId}
            """)
    int markCompleted(@Param("mdStorageId") long mdStorageId,
                      @Param("status") int status,
                      @Param("chunkCount") int chunkCount,
                      @Param("vectorCount") int vectorCount,
                      @Param("embeddingModel") String embeddingModel);

    /**
     * 标记处理失败 —— 记下原因,运营在前端能看到「为什么没成功」。
     *
     * @param mdStorageId 文件 ID
     * @param status      状态码(失败)
     * @param errorMsg    失败原因(调用方负责截到列宽以内)
     * @return 影响行数
     */
    @Update("""
            UPDATE t_ai_customer_service_md_storage
               SET status = #{status}, error_msg = #{errorMsg}, update_time = now()
             WHERE id = #{mdStorageId}
            """)
    int markFailed(@Param("mdStorageId") long mdStorageId,
                   @Param("status") int status,
                   @Param("errorMsg") String errorMsg);

    /**
     * 文件管理列表 —— 分页查(不含向量,只查文件本身)。
     *
     * @param kbId   知识库 ID;null = 不按知识库过滤
     * @param status 处理状态;null = 不按状态过滤
     * @param limit  每页多少条
     * @param offset 跳过多少条
     * @return 文件列表
     */
    @Select("""
            SELECT * FROM t_ai_customer_service_md_storage
             WHERE deleted = false
               AND (CAST(#{kbId} AS bigint) IS NULL OR kb_id = CAST(#{kbId} AS bigint))
               AND (CAST(#{status} AS int) IS NULL OR status = CAST(#{status} AS int))
             ORDER BY create_time DESC, id DESC
             LIMIT #{limit} OFFSET #{offset}
            """)
    List<AiCustomerServiceMdStorageDO> listFiles(@Param("kbId") Long kbId,
                                                  @Param("status") Integer status,
                                                  @Param("limit") int limit,
                                                  @Param("offset") int offset);

    /**
     * 数一下文件总数 —— 列表分页要拿总数。
     *
     * @param kbId   知识库 ID;null = 不按知识库过滤
     * @param status 处理状态;null = 不按状态过滤
     * @return 总条数
     */
    @Select("""
            SELECT count(*) FROM t_ai_customer_service_md_storage
             WHERE deleted = false
               AND (CAST(#{kbId} AS bigint) IS NULL OR kb_id = CAST(#{kbId} AS bigint))
               AND (CAST(#{status} AS int) IS NULL OR status = CAST(#{status} AS int))
            """)
    long countFiles(@Param("kbId") Long kbId, @Param("status") Integer status);

    /**
     * 改备注 —— 只改 {@code remark} 一列。
     *
     * <p>⚠️ <b>别用 MyBatis Plus 的 {@code updateById} 代替它</b>:那个方法按实体里非 null 的字段拼 SET,
     * 哪天有人顺手多填一个字段(比如 status),就会把没打算改的值一起覆盖掉。
     * 这里显式写死 SET 列表。
     *
     * @param id     文件 ID
     * @param remark 新备注(null = 清空)
     * @return 影响行数(0 = 文件不存在)
     */
    @Update("""
            UPDATE t_ai_customer_service_md_storage
               SET remark = #{remark}, update_time = now()
             WHERE id = #{id} AND deleted = false
            """)
    int updateRemark(@Param("id") long id, @Param("remark") String remark);

    /** 状态常量:待处理 */
    int STATUS_PENDING = AiCustomerServiceMdStatusEnum.PENDING.getCode();
    /** 状态常量:向量化中 */
    int STATUS_VECTORIZING = AiCustomerServiceMdStatusEnum.VECTORIZING.getCode();
    /** 状态常量:已完成 */
    int STATUS_COMPLETED = AiCustomerServiceMdStatusEnum.COMPLETED.getCode();
    /** 状态常量:失败 */
    int STATUS_FAILED = AiCustomerServiceMdStatusEnum.FAILED.getCode();
}
