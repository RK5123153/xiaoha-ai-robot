package com.quanxiaoha.xiaohaairobot.service;

import com.quanxiaoha.xiaohaairobot.model.vo.chat.NewChatReqVO;
import com.quanxiaoha.xiaohaairobot.model.vo.chat.NewChatRspVO;

/**
 * 对话业务 —— 「会话生命周期」的入口(新建对话等)。
 *
 * <p>⚠️ 和 {@link ChatSessionService} 的分工:那个是「<b>归档</b>」—— 每轮对话结束后把消息写进
 * PostgreSQL;本接口是「<b>建会话</b>」—— 前端点「开启新对话」时先把会话头建出来。
 * 建出来的 uuid 是同一个值:前端拿它当 {@code ?chatId=} 传给聊天接口,之后每轮消息都归档到它下面。
 */
public interface ChatService {

    /**
     * 新建对话:分配一个会话 uuid,写入会话头(摘要取首条提问的前若干字)。
     *
     * @param newChatReqVO 入参(首条提问)
     * @return 会话 uuid + 摘要
     */
    NewChatRspVO newChat(NewChatReqVO newChatReqVO);
}
