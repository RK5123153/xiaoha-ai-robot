package com.quanxiaoha.xiaohaairobot.model.vo.chat;

import com.quanxiaoha.xiaohaairobot.model.common.BaseCursorQuery;
import jakarta.validation.constraints.NotBlank;
import lombok.Data;
import lombok.EqualsAndHashCode;
import lombok.NoArgsConstructor;

/**
 * 查询对话历史消息 —— 入参(游标分页)。
 *
 * <p>用法:
 * <ul>
 *   <li><b>不带 cursor</b> → 拿<b>最新</b>的一页(第 1 页 = 最近的消息);</li>
 *   <li><b>带上返回的 nextCursor</b> → 拿比它<b>更早</b>的一页,一直往上翻。</li>
 * </ul>
 *
 * <p>⚠️ <b>没有页码</b>:聊天是只追加的,用「第几页」定位会随着新消息进来而错位
 * (重复或漏消息),所以按「锚点行」定位(见 {@code CursorUtil})。
 */
@Data
@NoArgsConstructor
@EqualsAndHashCode(callSuper = true)
public class FindChatHistoryMessageReqVO extends BaseCursorQuery {

    /**
     * 对话 ID(= 前端传的 chatId = t_chat.uuid)。
     *
     * <p>⚠️ 空串也要拦:传空串查出来永远是空列表,前端会以为「这个会话没有消息」。
     */
    @NotBlank(message = "对话 ID 不能为空")
    private String chatId;
}
