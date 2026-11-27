package com.quanxiaoha.xiaohaairobot.model.vo.customer;

import com.quanxiaoha.xiaohaairobot.model.common.BasePageQuery;
import lombok.Data;
import lombok.EqualsAndHashCode;
import lombok.NoArgsConstructor;

/**
 * 文件管理列表的入参 —— 页码分页 + 可选过滤条件。
 *
 * <p>翻页参数({@code current} / {@code size})来自 {@link BasePageQuery},
 * 和聊天那套游标分页({@code BaseCursorQuery})是一对。
 *
 * <p>⚠️ 这里用<b>页码</b>而不是游标:文件管理是运营在后台翻页找文件,
 * 不是前端无限滚动 —— 页码 + 总数更符合这个场景(也知道一共多少个)。
 */
@Data
@NoArgsConstructor
@EqualsAndHashCode(callSuper = true)
public class MdFileListReqVO extends BasePageQuery {

    /** 知识库 ID;null = 不按知识库过滤 */
    private Long kbId;

    /** 处理状态;null = 不按状态过滤 */
    private Integer status;
}
