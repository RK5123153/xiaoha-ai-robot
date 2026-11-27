package com.quanxiaoha.xiaohaairobot.enums;

import lombok.AllArgsConstructor;
import lombok.Getter;

/**
 * AI 客服 Markdown 问答文件的处理状态 —— 对应 {@code t_ai_customer_service_md_storage.status}。
 *
 * <p>⚠️ <b>码值和数据库的 CHECK 约束是一一对应的,别改</b>:
 * 表上有 {@code ck_ai_cs_md_status CHECK (status IN (0, 1, 2, 3))},
 * 码值对不上,插入直接被数据库拒掉(报 "new row violates check constraint")。
 *
 * <p>状态流转(正常路径):
 * <pre>
 *   PENDING(0) ──异步线程领取──▶ VECTORIZING(1) ──切分+向量化成功──▶ COMPLETED(2)
 *        │                            │
 *        └────────────────────────────┴────失败──▶ FAILED(3)
 * </pre>
 *
 * <p>⚠️ <b>上传接口只负责落到 {@code PENDING}</b> —— 切分和向量化是异步线程干的活,
 * 不在上传请求里做(向量化的耗时是秒级到分钟级,同步做的话 HTTP 请求早超时了)。
 */
@Getter
@AllArgsConstructor
public enum AiCustomerServiceMdStatusEnum {

    /** 待处理(刚上传完,还没人去处理) */
    PENDING(0, "待处理"),
    /** 向量化中(异步线程已经领走了,正在切分 + 调 embedding 接口) */
    VECTORIZING(1, "向量化中"),
    /** 已完成(切分和向量化都成功了) */
    COMPLETED(2, "已完成"),
    /** 处理失败(看 error_msg 列) */
    FAILED(3, "失败");

    /** 状态码(和数据库 CHECK 约束一致) */
    private final Integer code;

    /** 中文说明 */
    private final String description;

    /**
     * 按码值找枚举 —— 读库时用。
     *
     * @param code 状态码
     * @return 对应的枚举;认不出来返回 null(库里出现了表定义之外的值)
     */
    public static AiCustomerServiceMdStatusEnum of(Integer code) {
        if (code == null) {
            return null;
        }
        for (AiCustomerServiceMdStatusEnum status : values()) {
            if (status.code.equals(code)) {
                return status;
            }
        }
        return null;
    }
}
