package com.quanxiaoha.xiaohaairobot.controller;

import com.quanxiaoha.xiaohaairobot.aspect.ApiOperationLog;
import com.quanxiaoha.xiaohaairobot.domain.dos.ChatMessageDO;
import com.quanxiaoha.xiaohaairobot.enums.ResponseCodeEnum;
import com.quanxiaoha.xiaohaairobot.exception.BizException;
import com.quanxiaoha.xiaohaairobot.model.vo.chat.FindChatHistoryMessageRspVO;
import com.quanxiaoha.xiaohaairobot.service.ChatSessionService;
import com.quanxiaoha.xiaohaairobot.utils.Response;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.annotation.Resource;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;
import java.util.Map;

/**
 * 会话详情接口 —— 数据来自 PostgreSQL 的 {@code t_chat} / {@code t_chat_message}。
 *
 * <p>和 {@code /v2/ai/chats/{chatId}}(读 Cassandra 的滑动窗口)<b>不是一回事</b>:
 * 那个只看得见最近 N 条消息(窗口外的被 TTL 回收了),这个看得见<b>全部</b>历史消息。
 *
 * <p>⚠️ 会话<b>列表</b>不在这里了 —— 统一走 {@code POST /chat/list}(游标分页,见 {@code ChatListController});
 * 这个控制器只留「按 uuid 看某个会话」和「软删会话」两件事,别再维护第二套列表查询。
 *
 * <p>⚠️ 安全:这几个接口目前是裸的,任何人拿到 uuid 就能读别人的会话历史;
 * 生产环境必须加鉴权(至少校验会话归属)—— uuid 只能算"不好猜",不能算访问控制。
 */
@RestController
@RequestMapping("/v13")
@Tag(name = "会话历史 · PostgreSQL", description = "/v13/chats —— 完整会话留档(数据源 t_chat / t_chat_message)")
public class ChatSessionController {

    /** 会话归档服务 */
    @Resource
    private ChatSessionService sessionService;

    /**
     * 查某个会话的<b>完整</b>消息历史(按时间顺序)。
     *
     * <p>⚠️ 这个接口一次性返回<b>全部</b>消息,没有分页 —— 消息很多时响应会很大。
     * 前端做「边滚边加载」请用 {@code POST /chat/message/list}(游标分页)。
     *
     * @param uuid 会话 uuid(= 前端传的 chatId)
     */
    @GetMapping("/chats/{uuid}")
    @ApiOperationLog(description = "查询会话完整历史")
    public Response<List<FindChatHistoryMessageRspVO>> chatHistory(@PathVariable String uuid) {
        // ⚠️ 先确认会话「存在且没被软删」:软删的会话列表里看不到,这儿也不该读得到
        if (!sessionService.exists(uuid)) {
            // 会话压根不存在或已被软删(业务码 20001);「会话在、但还没发过问」那种返回空列表
            throw new BizException(ResponseCodeEnum.CHAT_NOT_FOUND, HttpStatus.NOT_FOUND);
        }
        List<ChatMessageDO> messages = sessionService.listMessages(uuid);
        return Response.success(messages.stream()
                .map(FindChatHistoryMessageRspVO::of)
                .toList());
    }

    /**
     * 软删一个会话 —— 消息保留,会话从列表里消失。
     *
     * <p>⚠️ <b>这是「软删」,不是彻底删除</b>:行还在、消息还在,同一个 chatId 再来对话会被「复活」。
     * 要连数据一起清掉(物理删除 + 清 Cassandra 记忆窗口)→ 用 {@code POST /chat/delete}
     * (见 {@code ChatDeleteController})。
     *
     * @param uuid 会话 uuid
     */
    @DeleteMapping("/chats/{uuid}")
    @ApiOperationLog(description = "软删会话")
    public Response<Map<String, Object>> deleteChat(@PathVariable String uuid) {
        boolean deleted = sessionService.softDelete(uuid);
        return Response.success(Map.of("uuid", uuid, "deleted", deleted));
    }
}
