package com.quanxiaoha.xiaohaairobot.support;

/**
 * 一轮对话的「三种结局」—— 传给 {@link SseChatSupport#pump} 的收尾动作。
 *
 * <p>抽成具名类型而不是三个散落的 lambda:这三个回调有一套固定含义
 * (完成 / 没正文 / 出错),而且<b>「谁负责落库、落成什么状态」只有一处实现</b>
 * —— 以前 {@code ChatSupport} 和 {@code ChatCompletionService} 各写了一份,
 * 改一处忘了另一处,两种接口的归档状态就会对不上。
 */
public interface TurnHandler {

    /**
     * 流正常结束,而且有正文 —— 这一轮算成功。
     *
     * @param answer    本轮的完整正文(思考链不在这里)
     * @param reasoning 完整思考链(没有推理模型时是空串,不会是 null)
     */
    void onAnswer(String answer, String reasoning);

    /**
     * 流正常结束,但一条正文都没有(多半是思考链吃光了 max_tokens)。
     *
     * <p>⚠️ 厂商挂起这一轮时后端会自动重试(见 {@code app.chat-retry.pause-turn-attempts}),
     * 所以「没答出来」有两种:一次就没答出来、重试几次还是没答出来 ——
     * 给用户看的话要说清楚是哪一种,不然用户会以为「再点一次发送」就能好。
     *
     * @param finishReason 结束原因(可为 null)
     * @param attempts     这一轮总共试了几次(含第一次)
     */
    void onEmpty(String finishReason, int attempts);

    /** 流出错(上游挂了 / 连接断了) */
    void onError(Throwable error);
}
