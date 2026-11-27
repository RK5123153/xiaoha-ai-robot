package com.quanxiaoha.xiaohaairobot.model.vo.customer;

import com.quanxiaoha.xiaohaairobot.domain.dos.AiCustomerServiceMdStorageDO;
import com.quanxiaoha.xiaohaairobot.enums.AiCustomerServiceMdStatusEnum;
import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

import java.time.Instant;

/**
 * 文件管理列表里的一条 —— 一个问答文件。
 *
 * <p>把「文件本身」和「处理状态」摊平成前端直接能用的形状:
 * 前端不用自己再去查一次状态接口。
 */
@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
public class MdFileVO {

    /** 记录 ID */
    private Long id;

    /** 原始文件名 */
    private String originalFileName;

    /** 落盘后的文件名 */
    private String newFileName;

    /** 文件大小(字节) */
    private Long fileSize;

    /** 内容 SHA-256 */
    private String fileHash;

    /** 处理状态码:0待处理 1向量化中 2已完成 3失败 */
    private Integer status;

    /** 处理状态的中文说明 */
    private String statusDesc;

    /** 备注(运营自己写的) */
    private String remark;

    /** 切出来的块数 */
    private Integer chunkCount;

    /** 入库的向量条数 */
    private Integer vectorCount;

    /** 失败时的原因 */
    private String errorMsg;

    /** 用的向量模型 */
    private String embeddingModel;

    /** 所属知识库 ID */
    private Long kbId;

    /** 上传时间 */
    private Instant createTime;

    /** 更新时间 */
    private Instant updateTime;

    /**
     * DO → VO。
     *
     * @param record 文件记录
     * @return 前端要的形状
     */
    public static MdFileVO of(AiCustomerServiceMdStorageDO record) {
        AiCustomerServiceMdStatusEnum status = AiCustomerServiceMdStatusEnum.of(record.getStatus());
        return MdFileVO.builder()
                .id(record.getId())
                .originalFileName(record.getOriginalFileName())
                .newFileName(record.getNewFileName())
                .fileSize(record.getFileSize())
                .fileHash(record.getFileHash())
                .status(record.getStatus())
                .statusDesc((status != null) ? status.getDescription() : null)
                .remark(record.getRemark())
                .chunkCount(record.getChunkCount())
                .vectorCount(record.getVectorCount())
                .errorMsg(record.getErrorMsg())
                .embeddingModel(record.getEmbeddingModel())
                .kbId(record.getKbId())
                .createTime(record.getCreateTime())
                .updateTime(record.getUpdateTime())
                .build();
    }
}
