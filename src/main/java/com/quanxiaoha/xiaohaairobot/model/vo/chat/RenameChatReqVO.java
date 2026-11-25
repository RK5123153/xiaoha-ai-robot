package com.quanxiaoha.xiaohaairobot.model.vo.chat;

import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

/**
 * 重命名对话摘要 —— 入参(用户在左侧边栏给会话改标题)。
 *
 * <p>校验由控制器上的 {@code @Valid} 触发,失败走 {@code ApiExceptionHandler} → 400。
 *
 * <p>⚠️ <b>{@code id} 是 {@code t_chat} 的主键</b>(会话列表接口 {@code POST /chat/list}
 * 返回过这个字段),不是会话 uuid —— 会话列表的出参里两个都有,前端拿哪个都行,
 * 但这个接口按主键改(走主键索引,最快)。
 *
 * <p>⚠️ <b>摘要长度不在这里卡</b>:入库的是 {@code t_chat.summary}({@code varchar(60)}),
 * 超长由 service 截断(截断规则只有 {@code StringUtil#truncate} 一处实现),
 * 截断后的真实值会在响应里回给前端 —— 前端拿它刷新本地标题,别拿用户输入的原文。
 */
@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
public class RenameChatReqVO {

    /** 会话 ID(数据库自增主键) */
    @NotNull(message = "对话 ID 不能为空")
    private Long id;

    /** 新的会话摘要(标题) */
    @NotBlank(message = "对话摘要不能为空")
    private String summary;
}
