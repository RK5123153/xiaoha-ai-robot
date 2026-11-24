package com.quanxiaoha.xiaohaairobot.model.vo.chat;

import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;
import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

/**
 * 新建对话的入参 —— 前端点「开启新对话」后发出第一条提问时传它。
 *
 * <p>校验由控制器上的 {@code @Valid} 触发,失败走 {@code ApiExceptionHandler} → 400。
 */
@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
public class NewChatReqVO {

    /**
     * 用户消息(首条提问)—— 会话摘要从它截出来。
     *
     * <p>⚠️ 这条消息<b>不会</b>写进 {@code t_chat_message}:真正发问的那次请求归档时才会写
     * (见 {@code ChatSessionService#record}),两处都写历史里就重复了。
     */
    @NotBlank(message = "用户消息不能为空")
    @Size(max = 20000, message = "用户消息过长")
    private String message;
}
