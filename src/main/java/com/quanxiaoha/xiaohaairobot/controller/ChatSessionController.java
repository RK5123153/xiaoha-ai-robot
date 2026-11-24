package com.quanxiaoha.xiaohaairobot.controller;

import com.quanxiaoha.xiaohaairobot.aspect.ApiOperationLog;
import com.quanxiaoha.xiaohaairobot.domain.dos.ChatDO;
import com.quanxiaoha.xiaohaairobot.domain.dos.ChatMessageDO;
import com.quanxiaoha.xiaohaairobot.enums.ResponseCodeEnum;
import com.quanxiaoha.xiaohaairobot.exception.BizException;
import com.quanxiaoha.xiaohaairobot.service.ChatSessionService;
import com.quanxiaoha.xiaohaairobot.utils.Response;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.annotation.Resource;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 会话历史接口 —— 数据来自 PostgreSQL 的 {@code t_chat} / {@code t_chat_message}。
 *
 * <p>和 {@code /v2/ai/chats/{chatId}}(读 Cassandra 的滑动窗口)<b>不是一回事</b>:
 * 那个只看得见最近 N 条消息(窗口外的被 TTL 回收了),这个看得见<b>全部</b>历史消息。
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
     * 列出最近更新的会话 —— 会话列表用。
     *
     * @param limit 最多返回多少条(默认 50,上限 500)
     */
    @GetMapping("/chats")
    @ApiOperationLog(description = "查询会话列表")
    public Response<List<Map<String, Object>>> listChats(
            @RequestParam(value = "limit", defaultValue = "50") int limit) {
        // limit 兜个底:别让人传个 limit=1000000 把库拖垮
        // (Math.clamp 是 JDK 21 才有的,别降级 JDK —— 本项目 java.version=21)
        int safeLimit = Math.clamp(limit, 1, 500);
        return Response.success(sessionService.listRecent(safeLimit).stream()
                .map(ChatSessionController::toSummary)
                .toList());
    }

    /**
     * 查某个会话的<b>完整</b>消息历史(按时间顺序)。
     *
     * @param uuid 会话 uuid(= 前端传的 chatId)
     */
    @GetMapping("/chats/{uuid}")
    @ApiOperationLog(description = "查询会话完整历史")
    public Response<List<Map<String, Object>>> chatHistory(@PathVariable String uuid) {
        List<ChatMessageDO> messages = sessionService.listMessages(uuid);
        if (messages.isEmpty() && !sessionService.exists(uuid)) {
            // 会话压根不存在(业务码 20001);「会话在、但还没发过问」那种返回空列表
            throw new BizException(ResponseCodeEnum.CHAT_NOT_FOUND, HttpStatus.NOT_FOUND);
        }
        return Response.success(messages.stream()
                .map(ChatSessionController::toMessage)
                .toList());
    }

    /**
     * 软删一个会话 —— 消息保留,会话从列表里消失。
     *
     * @param uuid 会话 uuid
     */
    @DeleteMapping("/chats/{uuid}")
    @ApiOperationLog(description = "软删会话")
    public Response<Map<String, Object>> deleteChat(@PathVariable String uuid) {
        boolean deleted = sessionService.softDelete(uuid);
        return Response.success(Map.of("uuid", uuid, "deleted", deleted));
    }

    /** 会话摘要(列表里用) */
    private static Map<String, Object> toSummary(ChatDO c) {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("uuid", c.getUuid());
        out.put("summary", c.getSummary());
        out.put("model", c.getModel());
        // 最近一轮有没有走联网搜索(前端据此给会话加个「联网」标记)
        out.put("webSearch", c.getWebSearch());
        out.put("messageCount", c.getMessageCount());
        out.put("totalTokens", c.getTotalTokens());
        out.put("createTime", c.getCreateTime());
        out.put("updateTime", c.getUpdateTime());
        return out;
    }

    /** 一条消息(详情里用) */
    private static Map<String, Object> toMessage(ChatMessageDO m) {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("role", m.getRole());
        out.put("content", m.getContent());
        out.put("model", m.getModel());
        // 这一条是不是联网搜出来的(提问那条永远是 false,搜索发生在模型那一侧)
        out.put("webSearch", m.getWebSearch());
        // status 说明这一轮到底怎么了:completed / interrupted(模型没吐出正文) / error(调用出错)
        out.put("status", m.getStatus());
        out.put("tokenCount", m.getTokenCount());
        out.put("createTime", m.getCreateTime());
        return out;
    }
}
