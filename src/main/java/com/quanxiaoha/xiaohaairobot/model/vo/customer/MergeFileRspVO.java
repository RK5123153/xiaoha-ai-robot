package com.quanxiaoha.xiaohaairobot.model.vo.customer;

import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

/**
 * 「分片合并」的出参 —— 合并后的文件已经在知识库里了。
 */
@Data
@AllArgsConstructor
@NoArgsConstructor
@Builder
public class MergeFileRspVO {

    /** 合并后登记进知识库的文件 ID —— 后续查状态 / 改备注 / 删除都用它 */
    private Long mdStorageId;

    /** 原始文件名 */
    private String fileName;

    /** 文件大小(字节) */
    private Long fileSize;

    /**
     * 处理状态码:0待处理 1向量化中 2已完成 3失败(见 {@code AiCustomerServiceMdStatusEnum})。
     *
     * <p>⚠️ 合并完只是「进库了」,切分 + 向量化是异步线程干的活 —— 前端拿这个状态去轮询。
     */
    private Integer status;

    /** 处理状态的中文说明 */
    private String statusDesc;

    /**
     * 是不是<b>命中了库里已有的同一份文件</b>(内容一样,直接复用,没有重复入库)。
     *
     * <p>⚠️ 命中的常见场景:这份内容之前已经用「整文件上传」传过了 ——
     * 那时不会重复建一条记录、也不会重复向量化(embedding 接口照收钱,重复一遍就是白花)。
     */
    private Boolean duplicated;
}
