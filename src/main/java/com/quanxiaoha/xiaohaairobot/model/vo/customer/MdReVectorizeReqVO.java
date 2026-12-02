package com.quanxiaoha.xiaohaairobot.model.vo.customer;

import jakarta.validation.constraints.NotNull;
import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

/**
 * 「重新切分 + 重新向量化」的入参 —— {@code POST /customer-service/file/re-vectorize}。
 *
 * <p>⚠️ <b>不是改文件内容</b>:文件内容是不可改的(要换内容只能删了重传)。
 * 这个接口干的是「<b>按当前的切分参数,把已经入库的文件重新切一遍</b>」——
 * 改了 {@code app.customer-service.vectorize.*} 之后,靠它把新参数落到已有文件上。
 */
@Data
@AllArgsConstructor
@NoArgsConstructor
@Builder
public class MdReVectorizeReqVO {

    @NotNull(message = "文件 ID 不能为空")
    private Long id;
}
