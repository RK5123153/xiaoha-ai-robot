package com.quanxiaoha.xiaohaairobot.controller;

import com.quanxiaoha.xiaohaairobot.aspect.ApiOperationLog;
import com.quanxiaoha.xiaohaairobot.model.vo.chat.DeleteChatReqVO;
import com.quanxiaoha.xiaohaairobot.model.vo.chat.DeleteChatRspVO;
import com.quanxiaoha.xiaohaairobot.service.ChatService;
import com.quanxiaoha.xiaohaairobot.utils.Response;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.annotation.Resource;
import jakarta.validation.Valid;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * 删除对话接口 —— 左侧边栏里删掉某个会话。
 *
 * <p><b>和软删接口({@code DELETE /v13/chats/{uuid}})的区别,别用混</b>:
 * <ul>
 *   <li>软删:只标记 {@code deleted = true} —— 会话从列表里消失,消息<b>还留在库里</b>,
 *       同一个 chatId 再来对话还会被「复活」;</li>
 *   <li>本接口:彻底删除 —— 会话行、消息、Cassandra 记忆窗口全清,找不回来。</li>
 * </ul>
 *
 * <p>⚠️ 安全:裸接口 —— 拿到 uuid 就能删别人的会话,生产环境必须加鉴权(至少校验会话归属)。
 */
@RestController
@RequestMapping("/chat")
@Tag(name = "对话 · 删除", description = "/chat/delete —— 彻底删除会话(会话行 + 消息 + 记忆窗口)")
public class ChatDeleteController {

    /** 对话业务 */
    @Resource
    private ChatService chatService;

    /**
     * 删除对话。
     *
     * <p>入参:{@code {"uuid": "1c17f7cb-9c9c-4c00-a4b5-0877c1ffef75"}}(= 前端传的 chatId)。
     *
     * <p>出参:{@code {"success":true,"message":null,"errorCode":null,"data":{"uuid":"...","deleted":true}}}
     *
     * <p>会话不存在 → 404,错误码 20001(和查历史、软删的接口口径一致)。
     *
     * @param req 入参(会话 UUID)
     */
    @PostMapping("/delete")
    @ApiOperationLog(description = "删除对话")
    public Response<DeleteChatRspVO> deleteChat(@RequestBody @Valid DeleteChatReqVO req) {
        return Response.success(chatService.deleteChat(req));
    }
}
