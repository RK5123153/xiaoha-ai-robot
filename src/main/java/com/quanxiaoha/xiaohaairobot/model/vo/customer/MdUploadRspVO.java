package com.quanxiaoha.xiaohaairobot.model.vo.customer;

import com.quanxiaoha.xiaohaairobot.domain.dos.AiCustomerServiceMdStorageDO;
import com.quanxiaoha.xiaohaairobot.enums.AiCustomerServiceMdStatusEnum;
import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

/**
 * Markdown 问答文件上传的出参 —— 刚落库的那条记录。
 *
 * <p>⚠️ <b>把 id 回给前端</b>:上传只是第一步,后面还有异步的切分+向量化,
 * 前端要靠这个 id 去轮询「处理好了没」,也要靠它做后续的改备注 / 删除。
 * 只回一句「上传成功」的话,前端手里就只有一个文件名,后面几步全接不上。
 */
@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
public class MdUploadRspVO {

    /** 记录 ID —— 后续接口(改备注 / 删除 / 查处理状态)都用它定位 */
    private Long id;

    /** 运营上传时的原始文件名 */
    private String originalFileName;

    /** 落盘后的文件名(服务端生成的 UUID) */
    private String newFileName;

    /** 文件大小(字节) */
    private Long fileSize;

    /** 内容 SHA-256 —— 判重用,前端可以拿它显示「这个文件之前传过」 */
    private String fileHash;

    /** 内容 MD5 —— 以后走分片上传时,前端可以拿它直接去问「文件检查」(秒传/断点续传) */
    private String fileMd5;

    /** 处理状态码:0待处理 1向量化中 2已完成 3失败 */
    private Integer status;

    /** 处理状态的中文说明 */
    private String statusDesc;

    /**
     * DO → VO。
     *
     * @param record 刚落库的那行
     * @return 出参
     */
    public static MdUploadRspVO of(AiCustomerServiceMdStorageDO record) {
        AiCustomerServiceMdStatusEnum status = AiCustomerServiceMdStatusEnum.of(record.getStatus());
        return MdUploadRspVO.builder()
                .id(record.getId())
                .originalFileName(record.getOriginalFileName())
                .newFileName(record.getNewFileName())
                .fileSize(record.getFileSize())
                .fileHash(record.getFileHash())
                .fileMd5(record.getFileMd5())
                .status(record.getStatus())
                .statusDesc((status != null) ? status.getDescription() : null)
                .build();
    }
}
