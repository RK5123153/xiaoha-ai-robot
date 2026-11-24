package com.quanxiaoha.xiaohaairobot.domain.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.quanxiaoha.xiaohaairobot.domain.dos.ChatMessageDO;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;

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
}
