package com.quanxiaoha.xiaohaairobot.model.vo.customer;

import jakarta.validation.constraints.NotNull;
import lombok.Data;

/**
 * 删除问答文件的入参。
 */
@Data
public class MdDeleteReqVO {

    /** 文件 ID */
    @NotNull(message = "文件 ID 不能为空")
    private Long id;
}
