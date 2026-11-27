package com.quanxiaoha.xiaohaairobot.model.vo.customer;

import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;
import lombok.Data;

/**
 * 改备注的入参。
 *
 * <p>⚠️ 备注长度限制 200 字:表上 {@code remark} 是 {@code varchar(200)},超了插入会报
 * 「value too long for type character varying(200)」—— 那是 500,不是 400。
 */
@Data
public class MdRemarkReqVO {

    /** 文件 ID */
    @NotNull(message = "文件 ID 不能为空")
    private Long id;

    /** 新的备注 */
    @Size(max = 200, message = "备注最长 200 字")
    private String remark;
}
