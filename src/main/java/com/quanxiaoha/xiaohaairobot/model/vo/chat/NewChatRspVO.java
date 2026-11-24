package com.quanxiaoha.xiaohaairobot.model.vo.chat;

import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

/**
 * 新建对话的出参 —— 会话 uuid + 会话摘要。
 */
@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
public class NewChatRspVO {

    /** 会话摘要(首条提问的前若干字,前端会话列表里显示它) */
    private String summary;

    /**
     * 会话 uuid —— 后续这个对话里的每条消息都挂在这个 uuid 下面。
     *
     * <p>它同时也是前端传给聊天接口({@code ?chatId=})的会话标识:Cassandra 的上下文窗口、
     * PostgreSQL 的 {@code t_chat.uuid} 用的都是这一个值。
     */
    private String uuid;
}
