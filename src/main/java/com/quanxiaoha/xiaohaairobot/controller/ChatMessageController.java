package com.quanxiaoha.xiaohaairobot.controller;

import com.quanxiaoha.xiaohaairobot.aspect.ApiOperationLog;
import com.quanxiaoha.xiaohaairobot.model.vo.chat.ChatMessagePageRspVO;
import com.quanxiaoha.xiaohaairobot.model.vo.chat.FindChatHistoryMessageReqVO;
import com.quanxiaoha.xiaohaairobot.service.ChatService;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.annotation.Resource;
import jakarta.validation.Valid;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * 对话历史消息接口 —— 查某个会话的历史消息(游标分页)。
 *
 * <p>数据源是 PostgreSQL 的 {@code t_chat_message}(完整留档),
 * 和 {@code /v2/ai/chats/{chatId}}(读 Cassandra 的滑动窗口)不是一回事:
 * 那个只看得见最近 N 条,这个看得见全部、还能往上翻。
 *
 * <p>⚠️ 安全:和 {@code /v13/chats/**} 一样是裸的 —— 拿到 uuid 就能读别人的会话历史,
 * 生产环境必须加鉴权(至少校验会话归属)。
 */
@RestController
@RequestMapping("/chat")
@Tag(name = "对话 · 历史消息", description = "/chat/message/list —— 查询对话的历史消息(游标分页)")
public class ChatMessageController {

    /** 对话业务 */
    @Resource
    private ChatService chatService;

    /**
     * 查询历史消息 —— 用户翻看 AI 之前的回答。
     *
     * <p><b>怎么翻页</b>:
     * <ol>
     *   <li>不传 {@code cursor} → 拿到<b>最新</b>的一页(响应里 {@code data} 是按时间正序的,
     *       先问后答,前端直接往下渲染);</li>
     *   <li>把响应里的 {@code nextCursor} 原样传回来 → 拿到<b>更早</b>的一页,一直往上翻;</li>
     *   <li>{@code hasMore=false} 说明已经翻到头了。</li>
     * </ol>
     *
     * <p>⚠️ 游标<b>不能改</b>:改坏了会 400(而不是当成「没传」),
     * 否则前端会拿到最新的一页却以为那是下一页,历史直接重复。
     *
     * <p>响应里还带一个 {@code totalTurns}:这个会话<b>一共多少轮</b>。
     *   前端分页时只装得下一部分消息,不知道总共多少轮 ——
     *   而「第 k 轮」得从会话开头数起(反馈上报拿它当定位标识),
     *   没有这个数,长会话里的轮次号会整体偏移。
     *
     * @param req 入参(对话 ID + 每页条数[默认 10,上限 100] + 游标[可选])
     */
    @PostMapping("/message/list")
    @ApiOperationLog(description = "查询对话历史消息")
    public ChatMessagePageRspVO findChatHistoryMessages(
            @RequestBody @Valid FindChatHistoryMessageReqVO req) {
        return chatService.findChatHistoryMessages(req);
    }
}
