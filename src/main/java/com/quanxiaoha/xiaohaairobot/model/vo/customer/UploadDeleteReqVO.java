package com.quanxiaoha.xiaohaairobot.model.vo.customer;

import jakarta.validation.constraints.NotNull;
import lombok.Data;

/**
 * 删除上传会话的入参 —— {@code POST /customer-service/file/delete-upload}。
 *
 * <p>⚠️ <b>这个 id 是「上传会话」的 id,不是知识库文件的 id</b>:
 * 列表里两种行各有一套 id(两张表的序列,可能撞号),前端靠 {@code recordType} 区分,
 * 走不同的删除接口。
 */
@Data
public class UploadDeleteReqVO {

    /** 上传会话 ID(列表里 {@code recordType=upload} 那行的 id) */
    @NotNull(message = "上传会话 ID 不能为空")
    private Long id;
}
