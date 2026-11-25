package com.quanxiaoha.xiaohaairobot.model.vo.chat;

import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

/**
 * 回滚最后一轮 —— 出参。
 *
 * <p>两个数字分别对应两处存储:记忆窗口(Cassandra,给模型看的近场)和归档(PostgreSQL,给人看的全量)。
 * <b>两个都要回滚</b>,否则用户刷新页面会看到同一个问题问了两遍 ——
 * 原因见 {@code ChatSessionService#deleteLastTurn}。
 *
 * <p>⚠️ <b>两个数字不一定相等</b>,而且不等是对的:
 * 归档三种结局都收(完成 / 没正文 / 出错),记忆窗口只收成功的轮次。
 * 最后一轮失败时,归档里退掉了 2 条,记忆窗口里压根没有这一轮 → {@code memoryMessages} 是 0。
 * 这时候记忆窗口<b>不能</b>去退「最后一轮」—— 那样退掉的是上一轮,
 * 模型会凭空丢掉一段上下文(原因见 {@code ChatServiceImpl#rollbackLastTurn})。
 */
@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
public class RollbackTurnRspVO {

    /** 会话 UUID */
    private String uuid;

    /** 从记忆窗口(Cassandra)里删掉了几条消息(0 = 记忆窗口里没有这一轮,没动过) */
    private Integer memoryMessages;

    /** 从归档(PostgreSQL)里删掉了几条消息 */
    private Integer archivedMessages;
}
