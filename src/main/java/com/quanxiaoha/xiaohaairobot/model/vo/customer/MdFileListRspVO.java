package com.quanxiaoha.xiaohaairobot.model.vo.customer;

import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

import java.util.List;

/**
 * 文件管理列表的出参 —— 一页文件 + 总数。
 *
 * @param files  当前页的文件
 * @param total  总条数(前端算总页数用)
 * @param page   当前页号(从 1 开始)
 * @param size   每页条数
 */
@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
public class MdFileListRspVO {

    /** 当前页的文件 */
    private List<MdFileVO> files;

    /** 总条数 */
    private Long total;

    /** 当前页号 */
    private Integer page;

    /** 每页条数 */
    private Integer size;
}
