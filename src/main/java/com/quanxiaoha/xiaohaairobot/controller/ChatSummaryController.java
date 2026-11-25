package com.quanxiaoha.xiaohaairobot.controller;

import com.quanxiaoha.xiaohaairobot.aspect.ApiOperationLog;
import com.quanxiaoha.xiaohaairobot.model.vo.chat.RenameChatReqVO;
import com.quanxiaoha.xiaohaairobot.model.vo.chat.RenameChatRspVO;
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
 * 对话摘要接口 —— 改会话标题(左侧边栏里双击标题重命名)。
 *
 * <p>和会话列表({@code POST /chat/list})是同一块 UI:列表里的标题就是 {@code t_chat.summary}。
 *
 * <p>⚠️ 安全:裸接口 —— 拿到会话 ID 就能改别人的会话标题,
 * 生产环境必须加鉴权(至少校验会话归属)。
 */
@RestController
@RequestMapping("/chat/summary")
@Tag(name = "对话 · 摘要", description = "/chat/summary/** —— 重命名会话摘要(侧边栏标题)")
public class ChatSummaryController {

    /** 对话业务 */
    @Resource
    private ChatService chatService;

    /**
     * 重命名对话摘要。
     *
     * <p>入参:{@code {"id": 7, "summary": "重命名摘要"}}(id = 会话列表接口返回的会话 ID)。
     *
     * <p>出参:{@code {"success":true,"message":null,"errorCode":null,"data":{"id":7,"summary":"重命名摘要"}}}
     * —— {@code data.summary} 是<b>实际入库的那个值</b>(超长会被截断到列宽以内),
     * 前端拿它刷新本地标题,别拿用户输入的原文。
     *
     * <p>会话不存在(或者已被软删)→ 404,错误码 20001。
     *
     * @param req 入参(会话 ID + 新摘要)
     */
    @PostMapping("/rename")
    @ApiOperationLog(description = "重命名对话摘要")
    public Response<RenameChatRspVO> renameChatSummary(@RequestBody @Valid RenameChatReqVO req) {
        return Response.success(chatService.renameChatSummary(req));
    }
}
