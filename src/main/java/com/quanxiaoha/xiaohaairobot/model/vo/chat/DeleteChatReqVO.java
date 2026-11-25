package com.quanxiaoha.xiaohaairobot.model.vo.chat;

import jakarta.validation.constraints.NotBlank;
import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

/**
 * 删除对话 —— 入参。
 *
 * <p>校验由控制器上的 {@code @Valid} 触发,失败走 {@code ApiExceptionHandler} → 400。
 *
 * <p>⚠️ <b>这里删的是「彻底删除」</b>(行都没了),和 {@code DELETE /v13/chats/{uuid}} 的「软删」不是一回事:
 * <ul>
 *   <li>软删:只把 {@code deleted} 标成 true —— 会话从列表里消失,消息<b>还留在库里</b>,
 *       同一个 chatId 再来对话还会被「复活」;</li>
 *   <li>彻底删除:{@code t_chat} 的行物理删除,消息跟着外键级联一起删,
 *       Cassandra 里的记忆窗口也清掉 —— 删完就是真没了,找不回来。</li>
 * </ul>
 *
 * <p>⚠️ <b>用的是 uuid(= 前端传的 chatId)</b>,不是 {@code t_chat} 的主键 ——
 * 这个项目里会话的身份一直是 uuid(列表、详情、归档全用它)。
 */
@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
public class DeleteChatReqVO {

    /** 会话 UUID(= 前端传的 chatId) */
    @NotBlank(message = "对话 UUID 不能为空")
    private String uuid;
}
