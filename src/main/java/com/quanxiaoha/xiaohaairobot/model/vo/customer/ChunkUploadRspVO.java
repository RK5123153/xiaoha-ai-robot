package com.quanxiaoha.xiaohaairobot.model.vo.customer;

import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

/**
 * 「分片上传」的出参 —— 这一片传完了,现在整个文件传了几片。
 */
@Data
@AllArgsConstructor
@NoArgsConstructor
@Builder
public class ChunkUploadRspVO {

    /**
     * 上传会话 ID —— 前端回传它,就能锁定「是哪一次上传」。
     *
     * <p>⚠️ <b>同一批并行上传的分片要带上同一个 upload_id</b>:
     * 每一片上传时如果都不带,后端就没法确定它们属于同一次上传。
     */
    private String uploadId;

    /** 这一片的序号 */
    private Integer chunkNumber;

    /** 整个文件<b>已经传好</b>的分片数 —— 前端拿它显示进度 */
    private Integer uploadedChunks;

    /** 总分片数 —— 前端拿它算进度条 */
    private Integer totalChunks;
}
