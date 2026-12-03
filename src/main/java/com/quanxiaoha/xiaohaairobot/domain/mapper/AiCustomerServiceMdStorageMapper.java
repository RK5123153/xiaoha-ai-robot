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
 * 下面那些是这张表特有的查询(判重、领取任务、回写状态等)。
 *
 * <p>⚠️ <b>文件管理列表不在这儿</b>:列表要把「知识库文件」和「还没合并完的上传会话」
 *    混着列(见 {@code CustomerServiceFileListMapper}),那是跨两张表的查询。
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
     * 按内容 MD5 查<b>未删除</b>的记录 —— 「文件检查」接口判秒传用。
     *
     * <p>⚠️ <b>为什么不按知识库过滤</b>:内容判重({@link #selectByFileHash})本来就是全局的
     * —— 同一份内容在库里已经有了一份,再传一遍就是重复(而且会被那条老路直接拒掉)。
     * 秒传的答案必须和它一致,否则前端被告知「秒传成功」,合并时却又撞上「文件重复」。
     * 至于文件挂在哪个知识库,是另一回事(前端可以在文件列表里看)。
     *
     * <p>⚠️ <b>老的整文件上传记录这一列可能是空的</b>:没记 MD5 的老数据匹配不上,
     * 享受不到秒传 —— 这是「查不到就当没传过」的保守做法,不会把没传过的文件误判成传过。
     *
     * @param fileMd5 文件内容的 MD5(小写十六进制)
     * @return 查不到返回 null
     */
    @Select("""
            SELECT * FROM t_ai_customer_service_md_storage
             WHERE file_md5 = #{fileMd5} AND deleted = false
             ORDER BY id DESC
             LIMIT 1
            """)
    AiCustomerServiceMdStorageDO selectByMd5(@Param("fileMd5") String fileMd5);

    /**
     * 补记文件的 MD5 —— 老数据(整文件上传时代)这一列是空的,补上之后才能享受秒传。
     *
     * <p>⚠️ <b>只在「这一列本来就是空的」时才写</b>:已经有值就原样保留 ——
     * 免得后到的那个把先记的那个覆盖掉(理论上 MD5 都指向同一份内容,值是一样的,
     * 但多一次判断就不多一次意外)。
     *
     * @param id      文件 ID
     * @param fileMd5 文件 MD5
     * @return 影响行数
     */
    @Update("""
            UPDATE t_ai_customer_service_md_storage
               SET file_md5 = #{fileMd5}
             WHERE id = #{id} AND file_md5 IS NULL
            """)
    int fillMd5(@Param("id") long id, @Param("fileMd5") String fileMd5);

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
     * 领取<b>指定的一条</b>待处理任务 —— 把「待处理」改成「向量化中」。
     *
     * <p>⚠️ <b>这是事件路径专用的</b>:上传完立刻发事件,事件里带着刚入库的那个 ID,
     * 不用像轮询那样「挑一批」,直接点名要这一条。
     *
     * <p>⚠️ <b>「抢没抢到」看影响行数</b>:UPDATE 带了 {@code status = '待处理'} 的条件,
     * 抢到了返回 1,已经被别人(比如轮询线程)领走了返回 0。
     * <b>不用「先查后改」那两个动作</b> —— 中间有缝,别的线程可能插进来把这一行领走,
     * 于是同一份文件被向量化两遍:embedding 接口白花钱,向量表里还多出一份重复的向量。
     *
     * <p>⚠️ <b>不用 {@code @Options(flushCache = TRUE)}</b>:那是给 {@link #claimPending} 那种
     * 「{@code @Select} 里藏着 UPDATE」的写法准备的 —— 纯 SELECT 才会命中 MyBatis 一级缓存。
     * 这是条正经的 {@code @Update},MyBatis 本来就会在改完数据后清掉本地缓存。
     *
     * @param mdStorageId   文件 ID
     * @param pendingStatus 待处理的码值
     * @param status        领走后要改成的码值(向量化中)
     * @return 影响行数(1 = 抢到了,0 = 没抢到)
     */
    @Update("""
            UPDATE t_ai_customer_service_md_storage
               SET status = #{status}, update_time = now()
             WHERE id = #{mdStorageId}
               AND status = #{pendingStatus}
               AND deleted = false
            """)
    int claimOne(@Param("mdStorageId") long mdStorageId,
                 @Param("pendingStatus") int pendingStatus,
                 @Param("status") int status);

    /**
     * 碰一下这一行 —— 刷新 {@code update_time},当作「我还活着」的心跳。
     *
     * <p>⚠️ <b>为什么需要它</b>:「卡住的任务」是靠 {@code update_time} 旧不旧来判定的
     * (见 {@link #resetStaleTasks})。向量化一个大文件要跑好几分钟,期间没人碰这一行,
     * {@code update_time} 就一直是「领任务时」那个时间 —— 等它超过超时阈值,
     * 回收逻辑会以为这个任务死了,把它放回「待处理」,于是<b>同一份文件被向量化两遍</b>
     * (embedding 接口白花钱,向量表里还多出一份重复的向量)。
     * 每处理完一批就碰一下,这一行就一直是「热的」,不会被误回收。
     *
     * @param mdStorageId 文件 ID
     * @param status      当前应有的状态(不是这个状态就别碰 —— 免得碰了别人的行)
     * @return 影响行数
     */
    @Update("""
            UPDATE t_ai_customer_service_md_storage
               SET update_time = now()
             WHERE id = #{mdStorageId}
               AND status = #{status}
            """)
    int touch(@Param("mdStorageId") long mdStorageId, @Param("status") int status);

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
     * 把文件打回「待处理」—— 改了切分参数之后,让它按新参数重新切一遍、重新向量化。
     *
     * <p>⚠️ <b>只放行「已完成」「失败」的文件</b>:「待处理」「向量化中」说明异步线程
     * 正拿着它干活(或者马上就有人去领它),这时候再打回「待处理」就是让它被处理两遍 ——
     * embedding 接口照收钱,向量表里还会多出一份重复的向量。
     *
     * <p>⚠️ <b>顺手把块数 / 向量数 / 错误信息清掉</b>:这三列说的是「上一次处理的结果」,
     * 重来一遍之前它们是过期的 —— 留着的话前端会看到「已完成、20 块」,
     * 而实际正在重新切。
     *
     * @param mdStorageId     文件 ID
     * @param pendingStatus   待处理的码值
     * @param completedStatus 已完成的码值
     * @param failedStatus    失败的码值
     * @return 影响行数(0 = 文件不存在,或者正处在「处理中」)
     */
    @Update("""
            UPDATE t_ai_customer_service_md_storage
               SET status = #{pendingStatus},
                   chunk_count = 0,
                   vector_count = 0,
                   error_msg = NULL,
                   update_time = now()
             WHERE id = #{mdStorageId}
               AND status IN (#{completedStatus}, #{failedStatus})
               AND deleted = false
            """)
    int resetToPending(@Param("mdStorageId") long mdStorageId,
                        @Param("pendingStatus") int pendingStatus,
                        @Param("completedStatus") int completedStatus,
                        @Param("failedStatus") int failedStatus);

    /**
     * 文件还在不在 —— 处理期间可能被人删掉了。
     *
     * <p>⚠️ <b>必须带 {@code flushCache = TRUE}</b>:MyBatis 的一级缓存(见 {@link #claimPending})
     * 会让「参数完全相同」的第二次查询直接返回缓存结果、<b>SQL 根本不再执行</b>。向量化要跑几十秒,
     * 这中间文件完全可能被人删掉 —— 缓存会把这个事实藏起来,于是代码以为文件还在,
     * 往向量表里插了一份属于「已删文件」的向量。
     *
     * @param mdStorageId 文件 ID
     * @return true = 还在(且没被删)
     */
    @Select("""
            SELECT EXISTS (
                SELECT 1 FROM t_ai_customer_service_md_storage
                 WHERE id = #{mdStorageId} AND deleted = false
            )
            """)
    @Options(flushCache = Options.FlushCachePolicy.TRUE)
    boolean existsById(@Param("mdStorageId") long mdStorageId);

    /**
     * 查一批文件里「还活着」的 ID —— 没删、已完成、知识库对得上。
     *
     * <p>⚠️ <b>为什么要单独查这一下</b>:向量库(PGvector)只管向量,不知道文件现在的状态。
     * 检索出来的候选可能属于「刚被删掉」或「还在处理中」的文件,
     * 拿这些块去回答用户,等于拿已经作废的知识糊弄人 —— 所以要回文件表核对一遍。
     *
     * <p>⚠️ <b>用 JSON 参数而不是 {@code <foreach>}</b>:注解里的 {@code <script>} + {@code <foreach>}
     * 是出了名的坑(MyBatis 只有在字符串正好以 {@code <script>} 开头时才走 XML 解析),
     * 用普通占位符 + {@code jsonb_array_elements} 更稳(见本类的 {@code selectAliveIds})。
     *
     * <p>⚠️ <b>知识库是「精确对上」,不是「没归库的也算数」</b>:
     * {@code kb_id IS NULL} 的文件(没归到任何知识库的)对<b>任何</b>知识库都不算数 ——
     * 否则「商城的问题」能把「星球的知识」捞出来,隔离就白做了。
     * 文件必须恰好属于一个知识库(没指定时落到默认知识库,见 {@code KnowledgeBaseService})。
     * ⚠️ 这个口径必须和向量路({@code eq(kbId, N)})、ES 路({@code kb_id == N})一字不差,
     * 否则三路看到的文件集合不一样,融合出来的结果就是「有的知识只在某一路能查到」。
     *
     * @param idsJson        文件 ID 数组的 JSON 文本
     * @param kbId           知识库 ID;null = 不按知识库过滤(查全部)
     * @param completedStatus 「已完成」的状态码
     * @return 还活着的文件 ID
     */
    @Select("""
            SELECT id FROM t_ai_customer_service_md_storage
             WHERE deleted = false
               AND status = #{completedStatus}
               AND id IN (
                     SELECT (j::text)::bigint
                       FROM jsonb_array_elements(CAST(#{idsJson} AS jsonb)) AS j
                   )
               AND (CAST(#{kbId} AS bigint) IS NULL OR kb_id = CAST(#{kbId} AS bigint))
            """)
    List<Long> selectAliveIds(@Param("idsJson") String idsJson,
                              @Param("kbId") Long kbId,
                              @Param("completedStatus") int completedStatus);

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
