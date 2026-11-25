package com.quanxiaoha.xiaohaairobot.controller;

import com.quanxiaoha.xiaohaairobot.aspect.ApiOperationLog;
import com.quanxiaoha.xiaohaairobot.model.vo.chat.FindChatListReqVO;
import com.quanxiaoha.xiaohaairobot.model.vo.chat.FindChatListRspVO;
import com.quanxiaoha.xiaohaairobot.service.ChatService;
import com.quanxiaoha.xiaohaairobot.utils.CursorResponse;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.annotation.Resource;
import jakarta.validation.Valid;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * 历史对话列表接口 —— 左侧边栏的会话列表。
 *
 * <p>数据源是 PostgreSQL 的 {@code t_chat}(会话头),按<b>更新时间倒序</b>:
 * 跟某个会话聊完一轮,它的 update_time 会刷新,就排到列表最前面 —— 侧边栏要的就是这个。
 *
 * <p>⚠️ 安全:裸接口 —— 会话列表会把所有人的会话摘要列出来。
 * 生产环境必须按用户过滤(表里有 {@code user_id},但本项目还没接鉴权,一律留 null)。
 */
@RestController
@RequestMapping("/chat")
@Tag(name = "对话 · 历史对话列表", description = "/chat/list —— 历史对话列表(游标分页,按更新时间倒序)")
public class ChatListController {

    /** 对话业务 */
    @Resource
    private ChatService chatService;

    /**
     * 查询历史对话列表 —— 侧边栏往下翻。
     *
     * <p><b>怎么翻页</b>:
     * <ol>
     *   <li>不传 {@code cursor} → 最近更新的会话;</li>
     *   <li>把响应里的 {@code nextCursor} 原样传回来 → 更早更新的会话;</li>
     *   <li>{@code hasMore=false} 说明已经翻到底了。</li>
     * </ol>
     *
     * <p>⚠️ 列表里<b>没有软删的会话</b>(和会话列表的历史行为一致)。
     *
     * @param req 入参(每页条数[默认 10,上限 100] + 游标[可选]);
     *               这个接口没有必填项,所以<b>请求体可以整个省略</b>({@code required = false})
     */
    @PostMapping("/list")
    @ApiOperationLog(description = "查询历史对话列表")
    public CursorResponse<FindChatListRspVO> findChatList(
            @RequestBody(required = false) @Valid FindChatListReqVO req) {
        return chatService.findChatList(req);
    }
}
