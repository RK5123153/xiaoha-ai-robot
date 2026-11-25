package com.quanxiaoha.xiaohaairobot.model.common;

import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import lombok.Data;

/**
 * 游标分页请求基类 —— 所有「往下翻」的列表接口的入参都继承它。
 *
 * <p>⚠️ <b>子类别别加 {@code @Builder}</b>:Lombok 的 {@code @Builder} 只收集<b>本类</b>的字段,
 * 父类的 size / cursor 会被静默丢掉(编译能过,调用方却发现设不进去)。
 *
 * <p>⚠️ <b>校验要靠控制器上的 {@code @Valid} 才会生效</b>(级联校验父类字段)。
 */
@Data
public class BaseCursorQuery {

    /** 默认一页多少条 */
    public static final int DEFAULT_SIZE = 10;

    /** 一页最多多少条 */
    public static final int MAX_SIZE = 100;

    /**
     * 一页要多少条 —— 省略时用 {@link #DEFAULT_SIZE}。
     *
     * <p>⚠️ 上限 {@link #MAX_SIZE}:一页几百条长回答能把前端一次性渲染卡住,
     * 也把响应撑大;列表是「一段一段往下翻」的,没必要一次要那么多。
     */
    @Min(value = 1, message = "每页条数必须大于 0")
    @Max(value = MAX_SIZE, message = "每页条数不能超过 " + MAX_SIZE + " 条")
    private Integer size = DEFAULT_SIZE;

    /**
     * 游标 —— 上一页返回的 {@code nextCursor};不传 = 从最新的一页开始。
     *
     * <p>⚠️ 游标<b>不能乱填</b>:填错会直接 400(而不是当成「没传」),
     * 否则前端会以为拿到的是下一页、实际是最新的第一页 —— 数据直接重复。
     */
    private String cursor;

    /**
     * 实际生效的一页条数 —— 显式传了 null 时退回默认值。
     */
    public int sizeOrDefault() {
        return (size == null) ? DEFAULT_SIZE : size;
    }
}
