package com.quanxiaoha.xiaohaairobot.utils;

import lombok.Data;
import lombok.EqualsAndHashCode;

import java.util.List;

/**
 * 游标分页的响应体 —— {@link Response} 信封 + 翻页信息。
 *
 * <p>响应形状:
 * <pre>
 * {
 *   "success": true, "message": null, "errorCode": null,
 *   "data": [ ...本页数据... ],
 *   "size": 10,        // 本页条数
 *   "hasMore": true,   // 还有更早的数据吗
 *   "nextCursor": "..." // 下一页的游标(= 本页最后一行的锚点);hasMore=false 时为 null
 * }
 * </pre>
 *
 * <p>⚠️ <b>没有 total / current / pages</b>:游标分页拿不到「一共几页」——
 * 想要总条数就得再跑一条 COUNT(*),而聊天是只追加的,这个数字一直在变,参考价值不大。
 * 前端要「还有多少」看 {@code hasMore} 就行(见 {@link CursorUtil} 里为什么不用页码)。
 *
 * @param <T> 列表元素的类型
 */
@Data
@EqualsAndHashCode(callSuper = true)
public class CursorResponse<T> extends Response<List<T>> {

    /** 本页条数 */
    private int size;

    /** 还有没有更早的数据 */
    private boolean hasMore;

    /** 下一页的游标(拿它再请求一次就是更早的一页);{@code hasMore=false} 时为 null */
    private String nextCursor;

    /**
     * 成功响应。
     *
     * @param data       本页数据
     * @param size       本页条数
     * @param hasMore    还有没有更早的数据
     * @param nextCursor 下一页游标
     */
    public static <T> CursorResponse<T> of(List<T> data, int size, boolean hasMore, String nextCursor) {
        CursorResponse<T> response = new CursorResponse<>();
        response.setSuccess(true);
        response.setData(data);
        response.setSize(size);
        response.setHasMore(hasMore);
        response.setNextCursor(nextCursor);
        return response;
    }
}
