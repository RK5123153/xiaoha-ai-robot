package com.quanxiaoha.xiaohaairobot.model.vo.customer;

import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import lombok.Data;

/**
 * 文件管理列表的入参。
 *
 * <p>⚠️ 这里用<b>页码</b>而不是游标:文件管理是运营在后台翻页找文件,
 * 不是前端无限滚动 —— 页码 + 总数更符合这个场景(也知道一共多少个)。
 */
@Data
public class MdFileListReqVO {

    /** 知识库 ID;null = 不按知识库过滤 */
    private Long kbId;

    /** 处理状态;null = 不按状态过滤 */
    private Integer status;

    /** 页号(从 1 开始) */
    @Min(value = 1, message = "页号从 1 开始")
    private Integer page = 1;

    /** 每页条数 */
    @Min(value = 1, message = "每页至少 1 条")
    @Max(value = 100, message = "每页最多 100 条")
    private Integer size = 20;

    /** 页号(取不到或小于 1 时按 1) */
    public int pageOrDefault() {
        return (page == null || page < 1) ? 1 : page;
    }

    /** 每页条数(取不到或越界时按默认值 20) */
    public int sizeOrDefault() {
        if (size == null || size < 1) {
            return 20;
        }
        return Math.min(size, 100);
    }
}
