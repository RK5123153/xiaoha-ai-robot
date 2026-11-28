package com.quanxiaoha.xiaohaairobot.domain.dos;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

import java.time.Instant;

/**
 * 分片信息 DO —— 对应表 {@code t_file_chunk_info}。
 *
 * <p>一次上传的文件被切成若干片,每片传上来就在这里记一行:这片是第几片、落在磁盘哪个位置、多大。
 * 「断点续传」靠这张表回答:哪几片已经传过了(前端只补传缺的那几片)。
 *
 * <p>⚠️ <b>分片序号从 0 开始</b>(表上有 {@code ck_file_chunk_number CHECK (chunk_number >= 0)}),
 * 和前端切片时的下标一致 —— 差一位,前端就会把第 0 片重传一遍、把最后一片漏掉。
 *
 * <p>⚠️ <b>时间字段用 {@link Instant} 而不是 {@code LocalDateTime}</b>:表里的列是
 * {@code timestamptz}(带时区),理由同 {@link AiCustomerServiceMdStorageDO}。
 */
@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
@TableName("t_file_chunk_info")
public class FileChunkInfoDO {

    /** 主键,数据库自增 */
    @TableId(type = IdType.AUTO)
    private Long id;

    /** 所属上传会话 ID —— 见 {@code t_ai_customer_service_file_storage.id} */
    private Long fileId;

    /** 所属上传会话的 upload_id(冗余一份:排查问题时不用来回 join) */
    private String uploadId;

    /** 文件 MD5(冗余一份:同一份内容的历史会话也能靠它查出来) */
    private String fileMd5;

    /** 分片序号(从 0 开始) */
    private Integer chunkNumber;

    /** 分片落盘的路径 —— 相对存储根目录 */
    private String chunkPath;

    /** 分片大小(字节) */
    private Long chunkSize;

    /** 分片自身的 MD5(可选:用来校验传上来的这一片有没有损坏) */
    private String chunkMd5;

    /** 创建时间(数据库默认值 CURRENT_TIMESTAMP —— <b>插入时别自己填</b>) */
    private Instant createTime;
}
