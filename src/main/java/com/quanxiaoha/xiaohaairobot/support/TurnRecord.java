package com.quanxiaoha.xiaohaairobot.support;

import com.quanxiaoha.xiaohaairobot.service.ChatSessionService;
import com.quanxiaoha.xiaohaairobot.service.ChatSessionService.TurnMeta;

/**
 * 一轮对话的「事实」—— 谁问了什么、模型答了什么、这一轮算成功还是失败。
 *
 * <p>落库的两个目标(记忆 / 归档)关心的都是这同一份事实,所以先把它收成一个不可变对象,
 * 再分发给各个落库目标(见 {@link TurnStore})。
 *
 * <p>⚠️ 这里只放<b>正文</b>,不放思考链:思考链进了上下文,模型后面几轮就会跟着英文推理流说话。
 */
public record TurnRecord(String chatId, String userMessage, String assistantAnswer,
                         TurnMeta meta, String status) {

    /**
     * 这一轮是不是「有正文、算成功」。
     *
     * <p>记忆只收成功的轮次(见 {@code CassandraMemoryStore});归档三种结局都收。
     */
    public boolean completed() {
        return ChatSessionService.STATUS_COMPLETED.equals(status);
    }
}
