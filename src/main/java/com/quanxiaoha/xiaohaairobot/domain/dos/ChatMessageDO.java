package com.quanxiaoha.xiaohaairobot.domain.dos;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

import java.time.Instant;

/**
 * 消息 DO —— 对应表 {@code t_chat_message}。
 *
 * <p>每轮对话落两条(user + assistant),按 {@code id} 递增就是时间顺序。
 * 数据库上有外键 {@code fk_chat_message_chat}(chat_uuid → t_chat.uuid,级联删除)。
 *
 * <p>字段取值受数据库 CHECK 约束:
 * <ul>
 *   <li>{@code role}:user / assistant / system</li>
 *   <li>{@code status}:completed / interrupted / error</li>
 * </ul>
 * 数据库里有 CHECK 兜底,Java 侧再挡一层(见 {@code ChatSessionService} 里的常量)。
 */
@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
@TableName("t_chat_message")
public class ChatMessageDO {

    /** 主键,数据库自增(同时充当排序键) */
    @TableId(type = IdType.AUTO)
    private Long id;

    /** 所属会话的外键(= t_chat.uuid) */
    private String chatUuid;

    private String content;

    /** 角色:user / assistant / system */
    private String role;

    /** 产出这条消息的模型(user 那条为 null) */
    private String model;

    /** 是否走联网搜索 */
    private Boolean webSearch;

    /**
     * 思考链(推理模型的思考过程全文)。
     *
     * <p>只挂在<b>助手</b>那条消息上(提问那条恒为 null)——
     * 供前端刷新页面后回看当时的思考过程。
     *
     * <p>⚠️ <b>它不进模型的上下文</b>:记忆(Cassandra)只收正文,思考链留在归档里当记录。
     */
    private String reasoning;

    /** 状态:completed / interrupted / error */
    private String status;

    /** 本条消息消耗的 token 数 */
    private Integer tokenCount;

    /** 创建时间(数据库默认值 CURRENT_TIMESTAMP) */
    private Instant createTime;
}
