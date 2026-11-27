package com.quanxiaoha.xiaohaairobot.model.vo.customer;

import jakarta.validation.constraints.NotBlank;
import lombok.Data;

/**
 * AI 客服提问的入参。
 *
 * <p>⚠️ <b>不传 {@code chatId}</b>:AI 客服这边是<b>无状态</b>的 ——
 * 每一问都独立地从知识库里检索答案,不接聊天记忆、也不归档到 {@code t_chat}。
 * 知识库问答本来就该「问一句答一句」,接着上一句的上下文反而容易跑偏。
 */
@Data
public class CustomerChatReqVO {

    /** 用户的问题 */
    @NotBlank(message = "问题不能为空")
    private String question;

    /** 知识库 ID;null = 查全部知识库 */
    private Long kbId;

    /** 用哪个模型(留空 = 默认模型) */
    private String model;

    /** 检索取几条;留空 = 用配置的默认值 */
    private Integer topK;
}
