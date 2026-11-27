package com.quanxiaoha.xiaohaairobot.service;

import com.quanxiaoha.xiaohaairobot.model.vo.chat.ChatMessagePageRspVO;
import com.quanxiaoha.xiaohaairobot.model.vo.chat.DeleteChatReqVO;
import com.quanxiaoha.xiaohaairobot.model.vo.chat.DeleteChatRspVO;
import com.quanxiaoha.xiaohaairobot.model.vo.chat.FindChatHistoryMessageReqVO;
import com.quanxiaoha.xiaohaairobot.model.vo.chat.FindChatListReqVO;
import com.quanxiaoha.xiaohaairobot.model.vo.chat.FindChatListRspVO;
import com.quanxiaoha.xiaohaairobot.model.vo.chat.NewChatReqVO;
import com.quanxiaoha.xiaohaairobot.model.vo.chat.NewChatRspVO;
import com.quanxiaoha.xiaohaairobot.model.vo.chat.RenameChatReqVO;
import com.quanxiaoha.xiaohaairobot.model.vo.chat.RenameChatRspVO;
import com.quanxiaoha.xiaohaairobot.model.vo.chat.RollbackTurnRspVO;
import com.quanxiaoha.xiaohaairobot.utils.CursorResponse;

/**
 * 对话业务 —— 「会话生命周期」的入口(新建对话等)。
 *
 * <p>⚠️ 和 {@link ChatSessionService} 的分工:那个管<b>归档本身</b>(每轮对话结束后写 PostgreSQL,
 * 以及归档侧的查询和回滚),本接口管<b>会话生命周期</b>(建会话 + 查历史 + 列表 + 重命名 + 删除 + 回滚),
 * 读写归档都走它。
 */
public interface ChatService {

    /**
     * 新建对话:分配一个会话 uuid,写入会话头(摘要取首条提问的前若干字)。
     *
     * @param newChatReqVO 入参(首条提问)
     * @return 会话 uuid + 摘要
     */
    NewChatRspVO newChat(NewChatReqVO newChatReqVO);

    /**
     * 查询对话的历史消息 —— 用户翻看 AI 之前的回答时用(游标分页,见 {@code CursorUtil})。
     *
     * <p>⚠️ 翻页方向:<b>不传游标 = 最新的一页</b>,把返回的 nextCursor 原样传回来 = 更早的一页
     *    (前端是「先显示最近聊了什么,用户往上滑才去翻更早的」)。
     *
     * @param req 入参(对话 ID + 每页条数 + 游标)
     * @return 本页消息(按时间正序)+ 翻页信息(还有没有更早的、下一页游标)+ 这个会话一共多少轮
     */
    ChatMessagePageRspVO findChatHistoryMessages(FindChatHistoryMessageReqVO req);

    /**
     * 查询历史对话列表 —— 侧边栏的会话列表(游标分页,按更新时间倒序)。
     *
     * @param req 入参(每页条数 + 游标)
     * @return 本页会话(最近更新的在前)+ 翻页信息(还有没有更早的、下一页游标)
     */
    CursorResponse<FindChatListRspVO> findChatList(FindChatListReqVO req);

    /**
     * 重命名对话摘要 —— 用户在左侧边栏给会话改标题。
     *
     * @param req 入参(会话 ID + 新摘要)
     * @return 实际入库的摘要(超长会被截断,前端拿它刷新本地标题)
     */
    RenameChatRspVO renameChatSummary(RenameChatReqVO req);

    /**
     * 删除对话 —— 用户在左侧边栏把某个会话删掉。
     *
     * <p><b>彻底删除</b>:会话行没了,消息跟着外键级联一起删,Cassandra 里的记忆窗口也清掉。
     * 和「软删」({@code DELETE /v13/chats/{uuid}})的区别见 {@link DeleteChatReqVO}。
     *
     * @param req 入参(会话 UUID)
     * @return 被删的会话 UUID
     */
    DeleteChatRspVO deleteChat(DeleteChatReqVO req);

    /**
     * 回滚最后一轮 —— 前端「重新生成」按钮的前置动作。
     *
     * <p><b>两处都要回滚</b>:记忆窗口(Cassandra,给模型看的近场)+ 归档(PostgreSQL,给人看的全量)。
     * 只回滚记忆窗口的话,用户刷新页面会看到同一个问题问了两遍
     * (历史接口读的是归档)—— 原因见 {@link ChatSessionService#deleteLastTurn}。
     *
     * @param uuid 会话 UUID
     * @return 两处各删掉了几条消息
     */
    RollbackTurnRspVO rollbackLastTurn(String uuid);
}
