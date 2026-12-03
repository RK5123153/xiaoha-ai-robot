package com.quanxiaoha.xiaohaairobot.model.vo.customer;

import com.quanxiaoha.xiaohaairobot.model.common.BasePageQuery;
import lombok.Data;
import lombok.EqualsAndHashCode;
import lombok.NoArgsConstructor;

import java.time.LocalDate;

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

    /**
     * 处理状态 —— <b>列表统一状态码</b>(见 {@code FileListStatusEnum});
     * null = 不按状态过滤。
     *
     * <p>0上传中 1待处理 2向量化中 3已完成 4失败
     *
     * <p>⚠️ <b>和数据库里的状态码不是一回事</b>:知识库文件表里是 0-3、
     * 上传会话表里是 0-4,换算在 SQL 里做(见 {@code CustomerServiceFileListMapper})。
     */
    private Integer status;

    /**
     * 文件名称 —— <b>模糊查询</b>(子串);null / 空 = 不过滤。
     *
     * <p>⚠️ 前端传的是「运营记得的那几个字」,不是完整文件名 —— 所以是子串匹配,
     * 而且<b>大小写不敏感</b>:运营记的可能是「faq.MD」。
     */
    private String fileName;

    /**
     * 创建时间的起点(<b>含当天</b>);null = 不限。
     *
     * <p>⚠️ 是「日期」不是「时间点」:前端给的是 {@code yyyy-MM-dd},
     *    库里存的是带时区的时间戳 —— 边界由 SQL 那边按服务器时区换算。
     */
    private LocalDate startDate;

    /**
     * 创建时间的终点(<b>含当天</b>);null = 不限。
     *
     * <p>⚠️ <b>含当天</b>:用户选「11 月 28 日」,指的是那天一整天,
     *    不是那天 00:00:00 —— 下午三点传的文件也得算进去。
     *    所以 SQL 那边比的是「第二天 00:00 之前」,不是「当天 00:00 之前」。
     */
    private LocalDate endDate;
}
