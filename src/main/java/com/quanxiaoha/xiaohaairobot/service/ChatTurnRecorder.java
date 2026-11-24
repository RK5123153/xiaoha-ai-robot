package com.quanxiaoha.xiaohaairobot.service;

import com.quanxiaoha.xiaohaairobot.support.TurnRecord;
import com.quanxiaoha.xiaohaairobot.support.TurnStore;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

import java.util.List;

/**
 * 一轮对话的落库编排 —— 把同一轮事实分发给各个落库目标。
 *
 * <p>目标清单由 Spring 装配(注入 {@code List<TurnStore>}),顺序按 {@code @Order}:
 * 记忆在前、归档在后 —— 记忆先写,就算 PostgreSQL 挂了,下一轮对话照样有上下文。
 *
 * <p>⚠️ <b>一个目标挂了不影响另一个</b>:记忆(Cassandra)抖一下,归档(PostgreSQL)照写。
 * 落库失败只该丢归档,不该让用户的对话报 500。
 */
@Component
public class ChatTurnRecorder {

    private static final Logger log = LoggerFactory.getLogger(ChatTurnRecorder.class);

    /** 所有落库目标(记忆 / 归档,按 @Order 排序) */
    private final List<TurnStore> stores;

    public ChatTurnRecorder(List<TurnStore> stores) {
        this.stores = stores;
    }

    /**
     * 把这一轮分发给各个落库目标。
     *
     * @param turn 这一轮的事实(谁问了什么、答了什么、算成功还是失败)
     */
    public void record(TurnRecord turn) {
        for (TurnStore store : this.stores) {
            try {
                store.store(turn);
            } catch (RuntimeException e) {
                // 记一条 WARN 就往下走:下一个目标照写
                log.warn("[turn] 落库失败,目标={},chatId={}: {}",
                        store.getClass().getSimpleName(), turn.chatId(), e.getMessage());
            }
        }
    }
}
