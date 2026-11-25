package com.quanxiaoha.xiaohaairobot.model.vo.chat;

import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

/**
 * 重命名对话摘要 —— 出参。
 *
 * <p>⚠️ <b>{@code summary} 是「实际入库的那个值」</b>,不是用户输入的原文:
 * 入库列是 {@code varchar(60)},超长会被截断(补省略号)。
 * 前端拿这个值刷新左侧边栏的标题,否则用户输入 80 个字、库里存 60 个字,
 * 刷新页面后标题会「变短」,看着像丢字。
 */
@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
public class RenameChatRspVO {

    /** 会话 ID */
    private Long id;

    /** 实际入库的摘要(已被截断到列宽以内) */
    private String summary;
}
