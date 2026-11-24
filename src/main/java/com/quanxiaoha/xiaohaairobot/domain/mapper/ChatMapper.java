package com.quanxiaoha.xiaohaairobot.domain.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.quanxiaoha.xiaohaairobot.domain.dos.ChatDO;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;
import org.apache.ibatis.annotations.Update;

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
     * 列出最近更新的会话(未删除)—— 会话列表用。
     *
     * <p>走部分索引 {@code idx_chat_update_time}({@code WHERE deleted = false} 的部分索引正好对得上)。
     *
     * @param limit 最多返回多少条
     */
    @Select("SELECT * FROM t_chat WHERE deleted = false ORDER BY update_time DESC LIMIT #{limit}")
    List<ChatDO> listRecent(@Param("limit") int limit);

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
