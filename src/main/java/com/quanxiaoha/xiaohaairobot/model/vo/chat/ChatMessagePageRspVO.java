package com.quanxiaoha.xiaohaairobot.model.vo.chat;

import com.quanxiaoha.xiaohaairobot.utils.CursorResponse;
import lombok.Data;
import lombok.EqualsAndHashCode;

import java.util.List;

/**
 * 历史消息分页的响应 —— 游标分页的信封 + 「这个会话一共多少轮」。
 *
 * <p>形状和 {@link CursorResponse} 一样(多一个 totalTurns):
 * <pre>
 * {
 *   "success": true, "message": null, "errorCode": null,
 *   "data": [ ...本页数据...(按时间正序,先问后答)... ],
 *   "size": 20,
 *   "hasMore": true,      // 还有更早的消息吗
 *   "nextCursor": "...",  // 下一页游标(= 本页最老那条的锚点)
 *   "totalTurns": 12      // 这个会话一共多少轮(= user 消息的条数)
 * }
 * </pre>
 *
 * <p>⚠️ <b>为什么要多带一个 totalTurns</b>:
 *   前端是「先加载最新的一页、用户往上滑才加载更早的」,所以它只知道<b>窗口里</b>有多少轮,
 *   不知道这个会话一共多少轮 —— 而「第 k 轮」必须是从<b>会话开头</b>数起的:
 *   反馈上报(POST /v2/ai/feedback)拿 turnIndex 当定位标识,
 *   数错了事后对账就指不到那条回答上。
 *   没有这个数,前端只能从窗口的起点算,长会话里轮次号会整体偏移。
 */
@Data
@EqualsAndHashCode(callSuper = true)
public class ChatMessagePageRspVO extends CursorResponse<FindChatHistoryMessageRspVO> {

    /**
     * 这个会话一共多少轮(= user 消息的条数)。
     *
     * <p>⚠️ 这是<b>实时数出来的</b>(不是 {@code t_chat.message_count} 那一列)——
     *    那一列对老数据不准,而轮次号是要拿去对账的,不能凑合。
     *
     * <p>用基本类型:这个数<b>永远</b>有一个值(数不出轮次就是 0),
     *    别让它在 JSON 里变成 {@code null} —— 前端拿它算轮次号,null 会变成 NaN。
     */
    private long totalTurns;

    /**
     * 造一个成功的分页响应。
     *
     * @param data       本页消息(按时间正序)
     * @param size       本页条数
     * @param hasMore    还有没有更早的
     * @param nextCursor 下一页游标(没有下一页时是 null)
     * @param totalTurns 这个会话一共多少轮
     */
    public static ChatMessagePageRspVO of(List<FindChatHistoryMessageRspVO> data, int size,
                                          boolean hasMore, String nextCursor, long totalTurns) {
        ChatMessagePageRspVO response = new ChatMessagePageRspVO();
        response.setSuccess(true);
        response.setData(data);
        response.setSize(size);
        response.setHasMore(hasMore);
        response.setNextCursor(nextCursor);
        response.setTotalTurns(totalTurns);
        return response;
    }
}
