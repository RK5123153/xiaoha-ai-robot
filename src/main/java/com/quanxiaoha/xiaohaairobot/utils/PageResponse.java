package com.quanxiaoha.xiaohaairobot.utils;

import lombok.Data;
import lombok.EqualsAndHashCode;

import java.util.List;

/**
 * 页码分页的响应体 —— {@link Response} 信封 + 翻页信息。
 *
 * <p>响应形状:
 * <pre>
 * {
 *   "success": true, "message": null, "errorCode": null,
 *   "data": [ ...本页数据... ],
 *   "total": 42,   // 总条数
 *   "size": 10,    // 每页条数
 *   "current": 1,  // 当前页号(从 1 开始)
 *   "pages": 5     // 总页数
 * }
 * </pre>
 *
 * <p>⚠️ <b>和游标分页({@link CursorResponse})是一对,形状刻意做成一样</b>:
 * {@code data} 是本页的数组,翻页信息在<b>信封层</b> —— 前端拆信封的那段代码
 * ({@code unwrap})两边通用,不用为「哪种分页」写两套。
 *
 * <p>⚠️ <b>别把翻页信息塞进 {@code data}</b>(比如 {@code data: {files: [...], total: 42}}):
 * 那样前端每次都要多写一层解包,而且和游标分页的形状对不上。
 *
 * <p>⚠️ <b>{@code pages} 一条都没有时是 0 而不是 1</b>:前端按「总页数 0」渲染「暂无数据」,
 * 按 1 渲染会多出一个点不动的空页面。
 *
 * @param <T> 列表元素的类型
 */
@Data
@EqualsAndHashCode(callSuper = true)
public class PageResponse<T> extends Response<List<T>> {

    /** 总条数(所有页加起来) */
    private long total;

    /** 每页条数 */
    private long size;

    /** 当前页号(从 1 开始) */
    private long current;

    /** 总页数 —— {@code ceil(total / size)};一条都没有时是 0 */
    private long pages;

    /**
     * 成功响应。
     *
     * @param data    本页数据
     * @param total   总条数
     * @param current 当前页号(从 1 开始)
     * @param size    每页条数
     * @return 装好翻页信息的响应
     */
    public static <T> PageResponse<T> of(List<T> data, long total, long current, long size) {
        PageResponse<T> response = new PageResponse<>();
        response.setSuccess(true);
        response.setData(data);
        response.setTotal(total);
        response.setCurrent(current);
        response.setSize(size);
        response.setPages(totalPages(total, size));
        return response;
    }

    /**
     * 总页数 —— {@code ceil(total / size)}。
     *
     * @param total 总条数
     * @param size  每页条数
     * @return 总页数;一条都没有时是 0
     */
    private static long totalPages(long total, long size) {
        if (total <= 0 || size <= 0) {
            return 0L;
        }
        return (total + size - 1) / size;
    }
}
