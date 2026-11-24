package com.quanxiaoha.xiaohaairobot.controller;

import com.quanxiaoha.xiaohaairobot.aspect.ApiOperationLog;
import com.quanxiaoha.xiaohaairobot.model.vo.chat.NewChatReqVO;
import com.quanxiaoha.xiaohaairobot.model.vo.chat.NewChatRspVO;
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
 * 新建对话接口 —— 前端点「开启新对话」后发出第一条提问时调它。
 *
 * <p>返回的 {@code uuid} 就是这个对话的唯一标识:前端把它当 {@code ?chatId=} 传给聊天接口,
 * 之后这个对话里的每条消息都会挂在它下面(Cassandra 的上下文窗口 + PostgreSQL 的完整归档)。
 *
 * <p>⚠️ 成功响应体是统一信封({@link Response}),<b>失败</b>响应体仍是 Spring 默认形状
 * (timestamp/status/error/message/path)—— 见 {@code ApiExceptionHandler} 的说明,别改形状。
 */
@RestController
@RequestMapping("/chat")
@Tag(name = "对话 · 新建会话", description = "/chat/** —— 新建对话(分配会话 uuid + 摘要)")
public class NewChatController {

    /** 对话业务 */
    @Resource
    private ChatService chatService;

    /**
     * 新建对话 —— 分配会话 uuid,把摘要和 uuid 返回给前端。
     *
     * @param newChatReqVO 入参(首条提问;空串会被参数校验拦下 → 400)
     */
    @PostMapping("/new")
    @ApiOperationLog(description = "新建对话")
    public Response<NewChatRspVO> newChat(@RequestBody @Valid NewChatReqVO newChatReqVO) {
        return Response.success(chatService.newChat(newChatReqVO));
    }
}
