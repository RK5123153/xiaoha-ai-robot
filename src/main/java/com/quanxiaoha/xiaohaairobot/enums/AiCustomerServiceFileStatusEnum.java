package com.quanxiaoha.xiaohaairobot.enums;

import lombok.AllArgsConstructor;
import lombok.Getter;

/**
 * 文件上传会话的状态 —— 对应 {@code t_ai_customer_service_file_storage.status}。
 *
 * <p>⚠️ <b>码值和数据库的 CHECK 约束是一一对应的,别改</b>:
 * 表上有 {@code ck_file_storage_status CHECK (status IN (0, 1, 2, 3, 4))},
 * 码值对不上,插入直接被数据库拒掉(报 "new row violates check constraint")。
 *
 * <p>这张表记的是「一次分片上传」的<b>会话</b>(不是一个文件):前端拿着文件 MD5 过来,
 * 后端建一条会话,分片一片片传进来,最后合并成完整文件、登记进知识库。
 *
 * <p>状态流转(正常路径):
 * <pre>
 *   UPLOADING(0) ──分片传完并合并──▶ PENDING(1) ──异步线程领取──▶ VECTORIZING(2) ──▶ COMPLETED(3)
 *        │                              │
 *        └──────────────────────────────┴────失败──▶ FAILED(4)
 * </pre>
 *
 * <p>⚠️ <b>和知识库文件表({@code t_ai_customer_service_md_storage})的状态是两套</b>:
 * 那张表是「文件在知识库里的处理状态」,这张表是「这次上传走到哪一步了」。
 * 一个文件可以有多条上传会话(传过又删了又传),但知识库里只留一条文件记录。
 */
@Getter
@AllArgsConstructor
public enum AiCustomerServiceFileStatusEnum {

    /** 上传中(分片还在一片片传) */
    UPLOADING(0, "上传中"),
    /** 上传成功,待处理(分片都齐了、已合并,等着进知识库) */
    PENDING(1, "上传成功，待处理"),
    /** 向量化中(异步线程已经领走了,正在切分 + 调 embedding 接口) */
    VECTORIZING(2, "向量化中"),
    /** 已完成(合并 + 向量化都成功了) */
    COMPLETED(3, "已完成"),
    /** 失败(看 error_msg 列) */
    FAILED(4, "失败");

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
    public static AiCustomerServiceFileStatusEnum codeOf(Integer code) {
        if (code == null) {
            return null;
        }
        for (AiCustomerServiceFileStatusEnum status : values()) {
            if (status.code.equals(code)) {
                return status;
            }
        }
        return null;
    }

    /**
     * 是不是「还没完事」的会话 —— 上传中 / 待处理。
     *
     * <p>⚠️ <b>只有这两种状态算「活跃」</b>:数据库上的唯一索引
     * {@code uk_file_storage_active_md5} 也正是按这两种状态建的 ——
     * 同一个 (文件 MD5, 知识库) 同时只能有一条活跃会话,前端重复点「上传」也不会开出两条。
     *
     * @return true = 还在流程里
     */
    public boolean isActive() {
        return this == UPLOADING || this == PENDING;
    }
}
