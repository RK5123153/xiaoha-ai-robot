package com.quanxiaoha.xiaohaairobot.domain.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.quanxiaoha.xiaohaairobot.domain.dos.ChatMessageDO;
import org.apache.ibatis.annotations.Delete;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;

import java.time.OffsetDateTime;
import java.util.List;

/**
 * 消息 Mapper —— 对应表 {@code t_chat_message}。
 *
 * <p>继承 {@link BaseMapper} 拿通用 CRUD;下面几个是这张表特有的查询。
 *
 * <p>这张表<b>没有</b>软删字段 —— 删会话时靠数据库的外键 {@code fk_chat_message_chat} 级联删掉消息。
 */
public interface ChatMessageMapper extends BaseMapper<ChatMessageDO> {

    /**
     * 列出某个会话的全部消息,按 id 递增(= 时间顺序)。
     *
     * <p>走索引 {@code idx_chat_message_chat_id}(chat_uuid, id)。
     *
     * @param chatUuid 会话 uuid
     */
    @Select("SELECT * FROM t_chat_message WHERE chat_uuid = #{chatUuid} ORDER BY id")
    List<ChatMessageDO> listByChatUuid(@Param("chatUuid") String chatUuid);

    /**
     * 统计某个会话的消息条数。
     *
     * @param chatUuid 会话 uuid
     */
    @Select("SELECT count(*) FROM t_chat_message WHERE chat_uuid = #{chatUuid}")
    long countByChatUuid(@Param("chatUuid") String chatUuid);

    /**
     * 取某个会话<b>最新</b>的若干条消息(没有游标时的第一页)。
     *
     * <p><b>排序:先按发布时间(create_time)倒序,再按 id 倒序。</b>
     * <ul>
     *   <li><b>主排序键是 create_time</b> —— 「消息按什么时候发生的排」才是用户看得懂的顺序,
     *       id 是数据库内部的自增主键,拿来排序对前端没有任何意义。</li>
     *   <li><b>id 是必须的「并列时的次序」</b>:表里的 create_time 取的是
     *       {@code CURRENT_TIMESTAMP},而 PostgreSQL 的 CURRENT_TIMESTAMP 是<b>事务开始时间</b>,
     *       同一轮问答(user + assistant)是<b>一个事务</b>里写的两条消息 —— 两条的 create_time
     *       <b>一模一样</b>(实测这个会话 52 条消息只有 26 个不同的 create_time)。
     *       只按 create_time 排,这两条谁先谁后是<b>未定义</b>的,翻页时会变成「先回答后提问」。
     *       加上 id 兜底,顺序才稳定。</li>
     * </ul>
     *
     * @param chatUuid 会话 uuid
     * @param limit    最多取多少条
     * @return 消息列表(<b>新的在前</b>);调用方要「先问后答」得自己把这一页倒过来
     */
    @Select("""
            SELECT id, chat_uuid, content, role, model, web_search, reasoning, status, token_count, create_time
              FROM t_chat_message
             WHERE chat_uuid = #{chatUuid}
             ORDER BY create_time DESC, id DESC
             LIMIT #{limit}
            """)
    List<ChatMessageDO> listLatest(@Param("chatUuid") String chatUuid, @Param("limit") int limit);

    /**
     * 取某个会话里<b>比游标更早</b>的若干条消息 —— 游标分页的「下一页」。
     *
     * <p>⚠️ <b>条件必须写成行值比较 {@code (create_time, id) < (?, ?)}</b>:
     * PostgreSQL 能把它当成复合索引的<b>边界条件</b>(Index Cond),整个查询就是一次
     * {@code Index Only Scan Backward},不用排序。
     * <p>写成 OR 展开({@code create_time < ? OR (create_time = ? AND id < ?)})就不行了 ——
     * 实测那种写法会退化成 {@code BitmapOr + Sort},越翻越慢。
     *
     * <p>⚠️ <b>配套索引</b>(新环境建表时带上):
     * <pre>
     * CREATE INDEX IF NOT EXISTS idx_chat_message_chat_create_id
     *     ON t_chat_message (chat_uuid, create_time, id);
     * </pre>
     *
     * @param chatUuid   会话 uuid
     * @param cursorTime 游标的时间锚点(消息的发布时间)
     * @param cursorId   游标的次序锚点(消息 ID)
     * @param limit      最多取多少条
     * @return 消息列表(<b>新的在前</b>);调用方要「先问后答」得自己把这一页倒过来
     */
    @Select("""
            SELECT id, chat_uuid, content, role, model, web_search, reasoning, status, token_count, create_time
              FROM t_chat_message
             WHERE chat_uuid = #{chatUuid}
               AND (create_time, id) < (CAST(#{cursorTime} AS timestamptz), #{cursorId})
             ORDER BY create_time DESC, id DESC
             LIMIT #{limit}
            """)
    List<ChatMessageDO> listBefore(@Param("chatUuid") String chatUuid,
                                    @Param("cursorTime") OffsetDateTime cursorTime,
                                    @Param("cursorId") long cursorId,
                                    @Param("limit") int limit);

    /**
     * 删掉指定的几条消息(限同一个会话)—— 回滚最后一轮时用。
     *
     * <p>⚠️ 带上 {@code chat_uuid} 条件:ids 是从某个会话里查出来的,
     * 但多写一个条件能挡住「id 串了」这种意外 —— 传进来的 id 就算属于别的会话,也不会误删。
     *
     * <p>⚠️ <b>ids 为空要拦在门外</b>:SQL 会拼成 {@code id IN ()},PostgreSQL 直接报语法错。
     * 这个方法是对外的,不能指望每个调用方都先判断一下。
     *
     * @param chatUuid 会话 uuid
     * @param ids      要删的消息 id(不能为空)
     * @return 影响行数
     */
    @Delete("""
            <script>
            DELETE FROM t_chat_message
             WHERE chat_uuid = #{chatUuid}
               AND id IN
               <foreach collection="ids" item="msgId" open="(" separator="," close=")">#{msgId}</foreach>
            </script>
            """)
    int deleteByIdsInChat(@Param("chatUuid") String chatUuid, @Param("ids") List<Long> ids);

    /**
     * 删掉指定的几条消息(限同一个会话)—— 空列表直接返回 0,不进数据库。
     *
     * <p>护栏在 Java 这边,不在 SQL 里:{@code id IN ()} 是语法错,
     * 而「没有要删的」本来就该是个 0,不是一次失败。
     *
     * @param chatUuid 会话 uuid
     * @param ids      要删的消息 id
     * @return 影响行数(0 = 没有要删的)
     */
    default int deleteByIds(String chatUuid, List<Long> ids) {
        if (ids == null || ids.isEmpty()) {
            return 0;
        }
        return deleteByIdsInChat(chatUuid, ids);
    }
}
