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
 * <p>校验由 {@code @Valid}(控制器参数上)触发,失败会走
 * {@code ApiExceptionHandler#handleMethodArgumentNotValid} → 400 + 字段级中文说明。
 */
@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
public class NewChatReqVO {

    /**
     * 用户消息(首条提问)—— 同时也是会话摘要的来源。
     *
     * <p>⚠️ 只在<b>建会话头</b>时用它算摘要,这条消息<b>不会</b>写进 {@code t_chat_message}:
     * 真正发问的那次请求归档时才会写(见 {@code ChatSessionService#record}),
     * 两处都写历史里就会出现两条一样的提问。
     */
    @NotBlank(message = "用户消息不能为空")
    @Size(max = 20000, message = "用户消息过长")
    private String message;
}
