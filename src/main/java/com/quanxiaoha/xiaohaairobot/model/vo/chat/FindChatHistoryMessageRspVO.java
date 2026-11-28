package com.quanxiaoha.xiaohaairobot.model.vo.chat;

import com.quanxiaoha.xiaohaairobot.domain.dos.ChatMessageDO;
import com.quanxiaoha.xiaohaairobot.utils.DateTimeUtil;
import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

import java.time.LocalDateTime;

/**
 * 查询对话历史消息 —— 出参(一条消息)。
 *
 * <p><b>时间字段:DO 层用 {@code Instant},VO 层用 {@link LocalDateTime}</b> —— 两层各取所需,别混:
 * <ul>
 *   <li><b>DO 层({@code ChatMessageDO.createTime}):{@code Instant}</b>。
 *       表里的列是 {@code timestamptz},pgjdbc 明确拒绝把它转成 {@code LocalDateTime}
 *       (报 "Cannot convert the column of type TIMESTAMPTZ to requested type java.time.LocalDateTime"),
 *       硬转还会悄悄丢掉时区,时间差 8 小时。</li>
 *   <li><b>VO 层(本类):{@link LocalDateTime}(东八区)</b>。
 *       这层是<b>给人看的</b>时间:序列化出来就是 {@code 2025-09-04 17:21:22}
 *       (项目统一的日期格式,见 {@code JacksonConfig}),前端直接显示,不用再转时区。
 *       转换时必须显式带时区({@code DateConstants.DISPLAY_ZONE}),不能靠机器默认时区。</li>
 * </ul>
 *
 * <p>比「教程版」多带了 model / webSearch / status / tokenCount:
 * 这几项归档时已经写进库了,前端拿历史消息时用得上
 * (比如把 status=interrupted 的那条标成「回答被中断」、把联网搜的那条标个角标)。
 */
@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
public class FindChatHistoryMessageRspVO {

    /** 消息 ID(数据库自增) */
    private Long id;

    /** 所属对话的 ID(= t_chat.uuid = 前端的 chatId) */
    private String chatId;

    private String content;

    /** 消息类型:user / assistant / system */
    private String role;

    /** 产出这条消息的模型(用户提问那条为 null) */
    private String model;

    /** 这条回答是不是联网搜出来的(提问那条永远是 false) */
    private Boolean webSearch;

    /**
     * 思考链(推理模型这一轮的思考过程全文)。
     *
     * <p>只有助手那条消息会有(提问那条恒为 null);没有推理模型时也是 null。
     * 前端刷新页面后靠它回看当时的思考过程 —— 跟流式时收到的 {@code event: thinking} 是同一份内容。
     */
    private String reasoning;

    /** 状态:completed / interrupted(模型没吐出正文) / error(调用出错) */
    private String status;

    /** 这条消息消耗的 token 数(提问那条是 0) */
    private Integer tokenCount;

    /** 发布时间(东八区本地时间) */
    private LocalDateTime createTime;

    /**
     * DO 转 VO。
     *
     * @param message 消息 DO
     */
    public static FindChatHistoryMessageRspVO of(ChatMessageDO message) {
        return FindChatHistoryMessageRspVO.builder()
                .id(message.getId())
                .chatId(message.getChatUuid())
                .content(message.getContent())
                .role(message.getRole())
                .model(message.getModel())
                .webSearch(message.getWebSearch())
                .reasoning(message.getReasoning())
                .status(message.getStatus())
                .tokenCount(message.getTokenCount())
                .createTime(DateTimeUtil.toLocalDateTime(message.getCreateTime()))
                .build();
    }
}
