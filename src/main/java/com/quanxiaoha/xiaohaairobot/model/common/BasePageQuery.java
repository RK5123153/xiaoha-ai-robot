package com.quanxiaoha.xiaohaairobot.model.common;

import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import lombok.Data;

/**
 * 页码分页请求基类 —— 所有「按页翻」的列表接口的入参都继承它。
 *
 * <p>和 {@link BaseCursorQuery}(游标分页)是一对:聊天历史那种「一直往下翻」的列表用游标
 * (只追加、随时可能有新消息插进来,页码会漂),运营后台「翻页找东西」的列表用页码
 * (用户要的是「第 3 页 / 共 5 页」,总条数本身就是有用的信息)。
 *
 * <p>⚠️ <b>子类别别加 {@code @Builder}</b>:Lombok 的 {@code @Builder} 只收集<b>本类</b>的字段,
 * 父类的 current / size 会被静默丢掉(编译能过,调用方却发现设不进去)。
 *
 * <p>⚠️ <b>校验要靠控制器上的 {@code @Valid} 才会生效</b>(级联校验父类字段)。
 *
 * @see com.quanxiaoha.xiaohaairobot.utils.PageResponse 对应的出参形状
 */
@Data
public class BasePageQuery {

    public static final int DEFAULT_SIZE = 10;

    public static final int MAX_SIZE = 100;

    /**
     * 当前页号 —— <b>从 1 开始</b>(不是 0)。
     *
     * <p>⚠️ 从 1 开始是给前端省事:第一页就是 {@code current = 1},
     * 不用在前端写「页码减 1」那种换算(换算错了就是「第一页点不出来」)。
     */
    @Min(value = 1, message = "页码必须大于 0")
    private Integer current = 1;

    /**
     * 一页要多少条 —— 省略时用 {@link #DEFAULT_SIZE}。
     *
     * <p>⚠️ 上限 {@link #MAX_SIZE}:页码分页要跳着扫(OFFSET),一页要太多既把响应撑大,
     * 也会让深翻页变慢 —— 列表是「一页一页找」的,没必要一次要那么多。
     */
    @Min(value = 1, message = "每页条数必须大于 0")
    @Max(value = MAX_SIZE, message = "每页条数不能超过 " + MAX_SIZE + " 条")
    private Integer size = DEFAULT_SIZE;

    public int currentOrDefault() {
        return (current == null || current < 1) ? 1 : current;
    }

    public int sizeOrDefault() {
        if (size == null || size < 1) {
            return DEFAULT_SIZE;
        }
        return Math.min(size, MAX_SIZE);
    }
}
