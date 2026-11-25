package com.quanxiaoha.xiaohaairobot.model.vo.chat;

import com.quanxiaoha.xiaohaairobot.domain.dos.ChatDO;
import com.quanxiaoha.xiaohaairobot.utils.DateTimeUtil;
import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

import java.time.LocalDateTime;

/**
 * 查询历史对话列表 —— 出参(一个会话)。
 *
 * <p>字段取的是「侧边栏要显示什么」:
 * <ul>
 *   <li>{@code uuid} —— 打开这个会话要用的 ID;</li>
 *   <li>{@code summary} —— 会话标题(首条提问的前若干字);</li>
 *   <li>{@code updateTime} —— 排序键,也是侧边栏显示「刚刚 / 昨天」用的;</li>
 *   <li>{@code model} / {@code webSearch} —— 给会话加个「用的哪个模型」「联网搜过」的角标;</li>
 *   <li>{@code messageCount} —— 这个会话有多少条消息。</li>
 * </ul>
 *
 * <p>⚠️ <b>时间字段是东八区本地时间</b>(序列化成 {@code 2026-11-25 09:28:05}),
 * 和项目里其它日期字段一个格式(见 {@code JacksonConfig})。
 */
@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
public class FindChatListRspVO {

    /** 会话 ID(数据库自增) */
    private Long id;

    /** 会话 UUID(= 前端的 chatId) */
    private String uuid;

    /** 会话摘要(标题) */
    private String summary;

    /** 这个会话用的模型(最后一次) */
    private String model;

    /** 最近一轮有没有走联网搜索 */
    private Boolean webSearch;

    /** 消息条数 —— <b>实时数出来的</b>,不是 t_chat.message_count 那一列(那列对老数据不准) */
    private Integer messageCount;

    /** 创建时间 */
    private LocalDateTime createTime;

    /** 更新时间(排序键) */
    private LocalDateTime updateTime;

    /**
     * DO 转 VO。
     *
     * @param chat 会话 DO
     */
    public static FindChatListRspVO of(ChatDO chat) {
        return FindChatListRspVO.builder()
                .id(chat.getId())
                .uuid(chat.getUuid())
                .summary(chat.getSummary())
                .model(chat.getModel())
                .webSearch(chat.getWebSearch())
                .messageCount(chat.getMessageCount())
                .createTime(DateTimeUtil.toLocalDateTime(chat.getCreateTime()))
                .updateTime(DateTimeUtil.toLocalDateTime(chat.getUpdateTime()))
                .build();
    }
}
