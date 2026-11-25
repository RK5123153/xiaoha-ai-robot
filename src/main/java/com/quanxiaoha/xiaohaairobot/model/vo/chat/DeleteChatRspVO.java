package com.quanxiaoha.xiaohaairobot.model.vo.chat;

import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

/**
 * 删除对话 —— 出参。
 *
 * <p>形状和软删接口({@code DELETE /v13/chats/{uuid}})返回的一致:{@code uuid} + {@code deleted},
 * 前端可以拿同一段逻辑处理「删掉了」这件事。
 */
@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
public class DeleteChatRspVO {

    /** 被删的会话 UUID */
    private String uuid;

    /** 是否真的删掉了(true = 行已经没了;会话不存在时接口直接 404,不会走到这里) */
    private Boolean deleted;
}
