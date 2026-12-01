package com.quanxiaoha.xiaohaairobot.model.vo.customer;

import cn.hutool.core.io.unit.DataSizeUtil;
import com.quanxiaoha.xiaohaairobot.enums.FileListStatusEnum;
import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

import java.time.Instant;

/**
 * 文件管理列表里的一条 —— <b>要么是一个知识库文件,要么是一个还没合并完的上传会话</b>。
 *
 * <p>⚠️ <b>列表里有两种行</b>(大文件分片上传带来的):
 * <ul>
 *   <li>{@code recordType=file} —— 已经进了知识库的文件(整文件上传的,或者分片合并完的);</li>
 *   <li>{@code recordType=upload} —— <b>还没合并完的上传会话</b>:大文件传到一半断了,
 *       文件还躺在磁盘上等着续传。它也占着唯一索引的坑位,列出来用户才能删掉它。</li>
 * </ul>
 * 两种行共用一套字段(没用的就是 null),前端靠 {@code recordType} 区分该怎么操作。
 *
 * <p>⚠️ <b>{@code status} 是「列表统一状态码」,不是数据库里的码值</b>:
 * 0上传中 1待处理 2向量化中 3已完成 4失败(见 {@link FileListStatusEnum})。
 * 换算在 SQL 里做,前端只认这一套。
 */
@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
public class MdFileVO {

    /**
     * 这一行是什么:{@code file} = 知识库文件,{@code upload} = 还没合并完的上传会话。
     *
     * <p>⚠️ <b>前端必须靠它区分</b>:两种行的 {@code id} 来自两张表(可能撞号),
     * 删除走的也不是同一个接口。
     */
    private String recordType;

    private Long id;

    /** 原始文件名 */
    private String originalFileName;

    /** 落盘后的文件名(上传会话还没合并,所以是 null) */
    private String newFileName;

    /** 文件大小(字节) */
    private Long fileSize;

    /**
     * 文件大小(人类可读,比如 {@code 13.88 KB})—— 前端直接显示,不用自己换算。
     *
     * <p>⚠️ 和 {@code fileSize} 并存:字节数得留着(前端有时要自己判断「是不是大文件」),
     * 人类可读的那份纯粹是省前端一道格式化。
     */
    private String fileSizeText;

    /** 内容 SHA-256(上传会话还没合并,所以是 null) */
    private String fileHash;

    /** 内容 MD5 —— 秒传认的就是它 */
    private String fileMd5;

    /** 处理状态码(列表统一状态码):0上传中 1待处理 2向量化中 3已完成 4失败 */
    private Integer status;

    /** 处理状态的中文说明 */
    private String statusDesc;

    /** 备注(运营自己写的) */
    private String remark;

    /** 切出来的块数(上传会话还没合并,所以是 null) */
    private Integer chunkCount;

    /** 入库的向量条数(上传会话还没合并,所以是 null) */
    private Integer vectorCount;

    /** 失败时的原因 */
    private String errorMsg;

    /** 用的向量模型(上传会话还没合并,所以是 null) */
    private String embeddingModel;

    /** 所属知识库 ID */
    private Long kbId;

    /**
     * 上传会话 ID(磁盘上分片目录的名字)—— 只有上传会话那行有。
     *
     * <p>⚠️ 前端不用拿它去拼路径(那是后端的事),这里给的是排查问题时看「是哪一次上传」用的。
     */
    private String uploadId;

    /** 已经传了多少片(只有上传会话那行有) */
    private Integer uploadedChunks;

    /** 一共要传多少片(只有上传会话那行有) */
    private Integer totalChunks;

    /** 这个上传会话什么时候过期(只有上传会话那行有)—— 过期后会被清理任务回收 */
    private Instant expireTime;

    /** 上传时间 */
    private Instant createTime;

    /** 更新时间 */
    private Instant updateTime;

    /**
     * 补上「人类可读的大小」和「状态说明」—— 这两个不是数据库里的列,是服务层算的。
     *
     * @return 自己(方便链式调用)
     */
    public MdFileVO fillDerived() {
        this.fileSizeText = fileSizeText(this.fileSize);
        FileListStatusEnum status = FileListStatusEnum.of(this.status);
        this.statusDesc = (status != null) ? status.getDescription() : null;
        return this;
    }

    /**
     * 字节数 → 人类可读(比如 {@code 13.88 KB})。
     *
     * <p>⚠️ {@code fileSize} 理论上可能为 null(老数据 / 手工插的行)——
     * Hutool 的 {@code format(long)} 会自动拆箱,null 直接 NPE。
     *
     * @param fileSize 字节数
     * @return 人类可读的大小;{@code fileSize} 为 null 时返回 null
     */
    private static String fileSizeText(Long fileSize) {
        return (fileSize == null) ? null : DataSizeUtil.format(fileSize);
    }
}
