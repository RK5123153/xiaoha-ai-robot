package com.quanxiaoha.xiaohaairobot.service;

import com.quanxiaoha.xiaohaairobot.support.TurnRecord;
import com.quanxiaoha.xiaohaairobot.support.TurnStore;
import org.springframework.core.annotation.Order;
import org.springframework.stereotype.Component;

/**
 * 归档落库目标 —— 把这一轮写进 PostgreSQL({@code t_chat} + {@code t_chat_message})。
 *
 * <p><b>三种结局都收</b>:失败的那一轮也要留痕 —— 不然会话列表里会凭空少一轮,
 * 用户看着像「没发过这条」。
 *
 * <p>真正的写库逻辑在 {@link ChatSessionService}(事务边界在那儿),这里只是把它接到端口上。
 */
@Component
@Order(2)
public class PostgresArchiveStore implements TurnStore {

    /** 会话归档服务(事务方法:一轮要么都写进去,要么都不写) */
    private final ChatSessionService sessions;

    public PostgresArchiveStore(ChatSessionService sessions) {
        this.sessions = sessions;
    }

    @Override
    public void store(TurnRecord turn) {
        sessions.record(turn.chatId(), turn.userMessage(), turn.assistantAnswer(),
                turn.meta(), turn.status(), turn.reasoning());
    }
}
