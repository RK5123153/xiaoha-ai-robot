package com.quanxiaoha.xiaohaairobot.service;

import com.quanxiaoha.xiaohaairobot.model.vo.chat.DeleteChatReqVO;
import com.quanxiaoha.xiaohaairobot.model.vo.chat.DeleteChatRspVO;
import com.quanxiaoha.xiaohaairobot.model.vo.chat.FindChatHistoryMessageReqVO;
import com.quanxiaoha.xiaohaairobot.model.vo.chat.FindChatHistoryMessageRspVO;
import com.quanxiaoha.xiaohaairobot.model.vo.chat.FindChatListReqVO;
import com.quanxiaoha.xiaohaairobot.model.vo.chat.FindChatListRspVO;
import com.quanxiaoha.xiaohaairobot.model.vo.chat.NewChatReqVO;
import com.quanxiaoha.xiaohaairobot.model.vo.chat.NewChatRspVO;
import com.quanxiaoha.xiaohaairobot.model.vo.chat.RenameChatReqVO;
import com.quanxiaoha.xiaohaairobot.model.vo.chat.RenameChatRspVO;
import com.quanxiaoha.xiaohaairobot.utils.CursorResponse;

/**
 * 对话业务 —— 「会话生命周期」的入口(新建对话等)。
 *
 * <p>⚠️ 和 {@link ChatSessionService} 的分工:那个管<b>归档</b>(每轮对话结束后写 PostgreSQL),
 * 本接口管<b>建会话</b>(前端点「开启新对话」时先建会话头)。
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
     * @param req 入参(对话 ID + 每页条数 + 游标)
     * @return 本页消息(按时间正序)+ 翻页信息(还有没有更早的、下一页游标)
     */
    CursorResponse<FindChatHistoryMessageRspVO> findChatHistoryMessages(FindChatHistoryMessageReqVO req);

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
}
