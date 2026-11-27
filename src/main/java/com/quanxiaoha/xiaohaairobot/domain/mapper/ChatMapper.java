package com.quanxiaoha.xiaohaairobot.domain.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.quanxiaoha.xiaohaairobot.domain.dos.ChatDO;
import org.apache.ibatis.annotations.Delete;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;
import org.apache.ibatis.annotations.Update;

import java.time.OffsetDateTime;
import java.util.List;

/**
 * 会话 Mapper —— 对应表 {@code t_chat}。
 *
 * <p>继承 {@link BaseMapper} 拿通用 CRUD;下面几个是这张表特有的查询。
 *
 * <p>⚠️ 软删没有用 {@code @TableLogic}:MyBatis Plus 的逻辑删除会把删除值当 String 参数拼进 SQL,
 * PostgreSQL 的 {@code boolean} 列会报「operator does not exist: boolean = character varying」。
 * 所以这里一律手写 SQL,查询条件显式带上 {@code deleted = false}。
 */
public interface ChatMapper extends BaseMapper<ChatDO> {

    /**
     * 按 uuid(= 前端的 chatId)查会话 —— 走唯一索引 {@code uk_chat_uuid}。
     *
     * <p>⚠️ <b>不过滤</b>软删:写记录前要先看看这个会话是不是已经被删过,
     * 已被软删的会话在这一轮对话里应该「复活」(把 deleted 改回 false),而不是报唯一键冲突。
     *
     * @param uuid 会话 uuid
     * @return 查不到返回 null
     */
    @Select("SELECT * FROM t_chat WHERE uuid = #{uuid}")
    ChatDO selectByUuid(@Param("uuid") String uuid);

    /**
     * 按 uuid 查<b>未删除</b>的会话 —— 走唯一索引 {@code uk_chat_uuid}。
     *
     * <p>和 {@link #selectByUuid} 的区别只在一个 {@code deleted = false}:
     * 详情/历史接口用它,会话列表({@code listLatestChats})也不显示软删的会话 —— 两边口径一致。
     *
     * @param uuid 会话 uuid
     * @return 查不到(或已软删)返回 null
     */
    @Select("SELECT * FROM t_chat WHERE uuid = #{uuid} AND deleted = false")
    ChatDO selectVisibleByUuid(@Param("uuid") String uuid);

    /**
     * 列出最近更新的会话(未删除)—— 会话列表的第一页(没有游标时)。
     *
     * <p><b>排序:按更新时间(update_time)倒序,同一时刻按 id 倒序。</b>
     * id 只是「并列时的稳定次序」:两个会话的 update_time 取的是
     * {@code CURRENT_TIMESTAMP}(事务开始时间),理论上可能撞在同一微秒上,
     * 不带 id 的话这时的先后是<b>未定义</b>的,翻页可能顺序不稳。
     *
     * <p>⚠️ <b>消息条数是实时数出来的</b>(子查询 {@code count(*)}),不用 {@code t_chat.message_count} 那一列 ——
     * 那一列对老数据不准(实测有会话记 0、实际有 2 条消息)。子查询按 chat_uuid 走索引,
     * 而且只有返回的那几行会算,代价可以忽略。
     *
     * <p>⚠️ <b>按 scene 过滤</b>:侧边栏「历史对话」只列普通聊天({@code chat}),
     * AI 客服的会话({@code customer_service})不该混进来。
     * 现在所有会话都是 {@code chat}(客服问答那条路径是无状态的、不写 t_chat),
     * 所以这一条暂时看不出差别 —— 等开始往 t_chat 里写别的场景,它就是必需的隔离了。
     *
     * <p>⚠️ <b>配套索引</b>(新环境建表时带上):
     * <pre>
     * CREATE INDEX IF NOT EXISTS idx_chat_update_id
     *     ON t_chat (update_time DESC, id DESC) WHERE deleted = false;
     * </pre>
     *
     * @param scene 场景(见 {@code ChatSessionService#SCENE_CHAT})
     * @param limit 最多返回多少条
     */
    @Select("""
            SELECT c.id, c.uuid, c.scene, c.summary, c.model, c.web_search, c.create_time, c.update_time,
                   (SELECT count(*) FROM t_chat_message m WHERE m.chat_uuid = c.uuid) AS message_count
              FROM t_chat c
             WHERE c.deleted = false
               AND c.scene = #{scene}
             ORDER BY c.update_time DESC, c.id DESC
             LIMIT #{limit}
            """)
    List<ChatDO> listLatestChats(@Param("scene") String scene, @Param("limit") int limit);

    /**
     * 列出<b>比游标更早更新</b>的会话 —— 会话列表的下一页。
     *
     * <p>⚠️ <b>条件必须写成行值比较 {@code (update_time, id) < (?, ?)}</b>:
     * PostgreSQL 能把它当成复合索引的<b>边界条件</b>(Index Cond),整个查询是一次
     * {@code Index Scan Backward},不用排序。写成 OR 展开就会退化成 {@code BitmapOr + Sort}。
     *
     * @param scene      场景(见 {@code ChatSessionService#SCENE_CHAT})
     * @param cursorTime 游标的时间锚点(会话的更新时间)
     * @param cursorId   游标的次序锚点(会话 ID)
     * @param limit      最多返回多少条
     */
    @Select("""
            SELECT c.id, c.uuid, c.scene, c.summary, c.model, c.web_search, c.create_time, c.update_time,
                   (SELECT count(*) FROM t_chat_message m WHERE m.chat_uuid = c.uuid) AS message_count
              FROM t_chat c
             WHERE c.deleted = false
               AND c.scene = #{scene}
               AND (c.update_time, c.id) < (CAST(#{cursorTime} AS timestamptz), #{cursorId})
             ORDER BY c.update_time DESC, c.id DESC
             LIMIT #{limit}
            """)
    List<ChatDO> listChatsBefore(@Param("scene") String scene,
                                  @Param("cursorTime") OffsetDateTime cursorTime,
                                  @Param("cursorId") long cursorId,
                                  @Param("limit") int limit);

    /**
     * 重命名会话摘要 —— 只改 {@code summary} 一列。
     *
     * <p>⚠️ <b>别用 MyBatis Plus 的 {@code updateById} 代替它</b>:那个方法按实体里非 null 的字段拼 SET,
     * 哪天有人顺手多填一个字段(比如 model),就会把没打算改的值一起覆盖掉;
     * 而且它<b>不区分软删</b> —— 已软删的会话照样能改,而它在列表里根本看不见。
     * 这里显式写死 SET 列表和 {@code deleted = false}。
     *
     * <p>⚠️ {@code update_time} 也刷新:侧边栏按更新时间倒序排,重命名算一次改动 ——
     * 改完的会话会排到前面(和「刚聊完一轮」的效果一致)。
     *
     * @param id      会话主键
     * @param summary 新的摘要
     * @return 影响行数(0 = 会话不存在,或者已被软删)
     */
    @Update("""
            UPDATE t_chat
               SET summary = #{summary}, update_time = now()
             WHERE id = #{id} AND deleted = false
            """)
    int renameSummaryById(@Param("id") Long id, @Param("summary") String summary);

    /**
     * 彻底删除一个会话 —— <b>连同它下面的消息一起删</b>。
     *
     * <p>⚠️ <b>消息是被外键级联删掉的</b>({@code fk_chat_message_chat} 的 {@code ON DELETE CASCADE}),
     * 所以这里<b>只有一条 DELETE</b>:不用「先删消息、再删会话」两趟,也不用开事务 ——
     * 一条语句本身就是原子的(要么整行连消息一起没了,要么什么都没动)。
     * (想自己先删消息的话,顺序必须是消息在前,否则外键会拦下来。)
     *
     * <p>⚠️ <b>和 {@link #softDeleteByUuid} 不是一回事</b>:这里是物理删除,行没了就是没了 ——
     * 「复活」那套逻辑(见 {@code ChatSessionService#ensureChatRow})对它无效:
     * 同一个 uuid 再来对话会建一行<b>新的</b>会话头。
     *
     * <p>⚠️ <b>不过滤软删</b>:软删过的会话行还在,照样能被彻底删除(用户就是想把它连数据一起清掉)。
     *
     * @param uuid 会话 uuid
     * @return 影响行数(0 = 没有这个会话)
     */
    @Delete("DELETE FROM t_chat WHERE uuid = #{uuid}")
    int hardDeleteByUuid(@Param("uuid") String uuid);

    /**
     * 累计消息条数 / token 消耗,并刷新模型、联网搜索标记和更新时间。
     *
     * <p>⚠️ 用 SQL 里的 {@code column = column + n} 做累加,而不是「查出来在 Java 里加一再写回」——
     * 后者在同一会话并发提问时会丢更新(两个请求都读到 message_count=4,各自写回 5)。
     *
     * <p>{@code model} 用 {@code COALESCE(#{model}, model)}:传 null 时保留原来的值,别把已有模型名抹成空。
     *
     * <p>{@code web_search} 记的是<b>最近一轮</b>有没有走联网搜索(每轮覆盖上一轮的值)——
     * 会话列表上前端就能看出「这次对话是联网查过的」。
     */
    @Update("""
            UPDATE t_chat
               SET message_count = message_count + #{messageDelta},
                   total_tokens  = total_tokens + #{tokenDelta},
                   model         = COALESCE(#{model}, model),
                   web_search    = #{webSearch},
                   update_time   = now()
             WHERE uuid = #{uuid}
            """)
    int accumulate(@Param("uuid") String uuid,
                   @Param("messageDelta") int messageDelta,
                   @Param("tokenDelta") int tokenDelta,
                   @Param("model") String model,
                   @Param("webSearch") boolean webSearch);

    /**
     * 回退消息条数 / token 消耗 —— 回滚最后一轮时把刚记上的那一轮抹掉。
     *
     * <p>⚠️ <b>不碰 {@code model} 和 {@code web_search}</b>:回滚只是撤掉一轮问答,
     * 「这个会话用的是哪个模型」「上一轮有没有联网搜索」是会话的属性,不该跟着退回去。
     *
     * <p>和 {@link #accumulate} 分成两个方法,就是为了这个差别 —— 合成一个的话
     * 每次调用都要传「model 保持不变 / web_search 保持不变」这种空值语义,容易传错。
     *
     * @param uuid         会话 uuid
     * @param messageDelta 消息条数增量(回滚传负数)
     * @param tokenDelta   token 增量(回滚传负数)
     * @return 影响行数
     */
    @Update("""
            UPDATE t_chat
               SET message_count = message_count + #{messageDelta},
                   total_tokens  = total_tokens + #{tokenDelta},
                   update_time   = now()
             WHERE uuid = #{uuid}
            """)
    int rewindCounts(@Param("uuid") String uuid,
                     @Param("messageDelta") int messageDelta,
                     @Param("tokenDelta") int tokenDelta);

    /**
     * 软删一个会话(连带记下删除时间)。
     *
     * @param uuid 会话 uuid
     * @return 影响行数(0 = 本来就不存在或已经删过了)
     */
    @Update("""
            UPDATE t_chat
               SET deleted = true, deleted_time = now(), update_time = now()
             WHERE uuid = #{uuid} AND deleted = false
            """)
    int softDeleteByUuid(@Param("uuid") String uuid);

    /**
     * 把软删的会话「复活」—— 同一个 chatId 又来对话了。
     *
     * @param uuid 会话 uuid
     * @return 影响行数
     */
    @Update("""
            UPDATE t_chat
               SET deleted = false, deleted_time = NULL, update_time = now()
             WHERE uuid = #{uuid} AND deleted = true
            """)
    int reviveByUuid(@Param("uuid") String uuid);
}
