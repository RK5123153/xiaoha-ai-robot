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
 * 会话 DO —— 对应表 {@code t_chat}。
 *
 * <p>它是「<b>完整留档</b>」的会话头:一条记录 = 一次 chatId 的完整生命周期(不像 Cassandra 那样
 * 只留最近一屏窗口快照、还被 TTL 回收)。
 *
 * <p>{@code uuid} 存的是前端传来的 chatId(和 Cassandra 的 conversationId 是同一个值),
 * 全局唯一 —— 靠它把 {@code t_chat_message} 挂到会话上(数据库里有 {@code fk_chat_message_chat} 外键)。
 *
 * <p>⚠️ {@code deleted} 是软删标记,但<b>没用</b> {@code @TableLogic} 注解:MyBatis Plus 的逻辑删除
 * 会把删除值当成 <b>String 参数</b> 拼进 SQL(PostgreSQL 里 {@code boolean = character varying} 会直接报类型错),
 * 所以这里改成手写 SQL(见 {@code ChatMapper#softDeleteByUuid}),查询条件也一律显式写 {@code deleted = false}。
 *
 * <p>⚠️ 时间字段用 {@link Instant} 而不是 {@code LocalDateTime}:表里的列是 {@code timestamptz}(带时区),
 * pgjdbc 明确拒绝把它转成 {@code LocalDateTime}(报 "Cannot convert the column of type TIMESTAMPTZ
 * to requested type java.time.LocalDateTime")—— 那个转换会悄悄丢掉时区,时间可能差 8 小时。
 * {@code Instant} 是 {@code timestamptz} 的正确类型,读写都能原样往返。
 */
@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
@TableName("t_chat")
public class ChatDO {

    /** 主键,数据库自增 */
    @TableId(type = IdType.AUTO)
    private Long id;

    /** 会话唯一标识(= 前端传的 chatId);数据库默认 gen_random_uuid(),但本项目总是显式给 */
    private String uuid;

    /** 用户 ID(本项目还没接鉴权,一律留 null) */
    private Long userId;

    /**
     * 会话场景 —— {@code chat}=普通聊天,{@code customer_service}=AI 客服。
     *
     * <p>⚠️ <b>列是 {@code NOT NULL DEFAULT 'chat'},但应用侧一律显式写</b>:
     * 靠数据库默认值兜底的话,哪天默认值改了或者插错了列,场景就悄悄变了,
     * 而场景变了会话列表就串了(AI 客服的会话混进普通聊天的侧边栏)。
     *
     * <p>取值见 {@code ChatSessionService#SCENE_CHAT} / {@code SCENE_CUSTOMER_SERVICE}。
     */
    private String scene;

    /** 会话摘要(默认取首条提问的前若干字) */
    private String summary;

    /** 本会话用的模型(最后一次) */
    private String model;

    /** 是否走联网搜索 */
    private Boolean webSearch;

    /** 消息条数(累计) */
    private Integer messageCount;

    /** token 消耗合计(累计) */
    private Integer totalTokens;

    /** 软删标记:true = 已删除,查询时要带上 {@code deleted = false} */
    private Boolean deleted;

    /** 软删时间 */
    private Instant deletedTime;

    /** 创建时间(数据库默认值 CURRENT_TIMESTAMP) */
    private Instant createTime;

    /** 更新时间(数据库默认值 CURRENT_TIMESTAMP) */
    private Instant updateTime;
}
