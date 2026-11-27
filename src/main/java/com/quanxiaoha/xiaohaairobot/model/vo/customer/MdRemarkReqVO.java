package com.quanxiaoha.xiaohaairobot.model.vo.customer;

import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;
import lombok.Data;

/**
 * 改备注的入参 —— {@code POST /customer-service/md/remark}(教程路径 {@code /md/update} 也收)。
 *
 * <p>⚠️ 备注长度限制 200 字:表上 {@code remark} 是 {@code varchar(200)},超了插入会报
 * 「value too long for type character varying(200)」—— 那是 500,不是 400。
 *
 * <p>⚠️ <b>备注允许留空</b>(教程里那版是 {@code @NotBlank}):留空 = 清掉备注,
 * 这是运营会做的事(「这条先不标注了」)。想强制必填的话,前端自己拦一道。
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
