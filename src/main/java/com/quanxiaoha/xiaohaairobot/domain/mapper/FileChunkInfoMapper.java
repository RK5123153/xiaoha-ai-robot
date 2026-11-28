package com.quanxiaoha.xiaohaairobot.domain.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.quanxiaoha.xiaohaairobot.domain.dos.FileChunkInfoDO;
import org.apache.ibatis.annotations.Delete;
import org.apache.ibatis.annotations.Insert;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;

import java.util.List;

/**
 * 分片信息 Mapper —— 对应表 {@code t_file_chunk_info}。
 *
 * <p>「断点续传」的核心:靠这张表回答「哪几片已经传过了」。
 */
public interface FileChunkInfoMapper extends BaseMapper<FileChunkInfoDO> {

    /**
     * 列出某个上传会话<b>已经传成功</b>的分片序号(从 0 开始,升序)。
     *
     * <p>⚠️ <b>按 {@code file_id} 查,不按 MD5 查</b>:同一个文件可能有多次上传会话
     * (传到别的知识库、上一次失败后重传),按 MD5 查会把<b>不同会话</b>的分片混在一起 ——
     * 前端拿着这份清单去续传,会以为某些片已经传过了,结果合并时文件是残缺的。
     *
     * @param fileId 上传会话 ID
     * @return 已上传的分片序号(没传过就是空列表)
     */
    @Select("""
            SELECT chunk_number FROM t_file_chunk_info
             WHERE file_id = #{fileId}
             ORDER BY chunk_number
            """)
    List<Integer> selectChunkNumbers(@Param("fileId") long fileId);

    /**
     * 列出某个上传会话的全部分片记录 —— 合并时用(要拿每一片的落盘路径和大小)。
     *
     * @param fileId 上传会话 ID
     * @return 分片记录(按序号升序)
     */
    @Select("""
            SELECT * FROM t_file_chunk_info
             WHERE file_id = #{fileId}
             ORDER BY chunk_number
            """)
    List<FileChunkInfoDO> selectByFileId(@Param("fileId") long fileId);

    /**
     * 记一片(传上来的分片)—— <b>同一片重传会覆盖</b>。
     *
     * <p>⚠️ <b>为什么用 ON CONFLICT 而不是先查再插</b>:分片是并行上传的,
     * 同一片重传(断点续传时前端可能重传某一片)如果走「先查再插」,
     * 两个请求会一起查到「没有」,然后一起插 —— 撞上唯一键 {@code uk_file_chunk_upload_number} 报错。
     * 交给数据库判重最省事:后写的覆盖先写的(旧的那片是残缺的,本来就该被覆盖)。
     *
     * @param fileId      上传会话 ID
     * @param uploadId    上传会话的 upload_id
     * @param fileMd5     文件 MD5
     * @param chunkNumber 分片序号
     * @param chunkPath   分片落盘的相对路径
     * @param chunkSize   分片大小
     * @param chunkMd5    分片自身的 MD5
     */
    @Insert("""
            INSERT INTO t_file_chunk_info (file_id, upload_id, file_md5, chunk_number, chunk_path, chunk_size, chunk_md5)
            VALUES (#{fileId}, #{uploadId}, #{fileMd5}, #{chunkNumber}, #{chunkPath}, #{chunkSize}, #{chunkMd5})
            ON CONFLICT (file_id, chunk_number)
            DO UPDATE SET chunk_path = EXCLUDED.chunk_path,
                          chunk_size = EXCLUDED.chunk_size,
                          chunk_md5 = EXCLUDED.chunk_md5
            """)
    void upsertChunk(@Param("fileId") long fileId,
                     @Param("uploadId") String uploadId,
                     @Param("fileMd5") String fileMd5,
                     @Param("chunkNumber") int chunkNumber,
                     @Param("chunkPath") String chunkPath,
                     @Param("chunkSize") long chunkSize,
                     @Param("chunkMd5") String chunkMd5);

    /**
     * 数一下这个会话已经传了几片 —— 合并前校验「齐不齐」。
     *
     * @param fileId 上传会话 ID
     * @return 已传分片数
     */
    @Select("""
            SELECT count(*) FROM t_file_chunk_info
             WHERE file_id = #{fileId}
            """)
    long countByFileId(@Param("fileId") long fileId);

    /**
     * 删掉这个会话的全部分片记录 —— 合并成功后清理。
     *
     * @param fileId 上传会话 ID
     * @return 影响行数
     */
    @Delete("""
            DELETE FROM t_file_chunk_info
             WHERE file_id = #{fileId}
            """)
    int deleteByFileId(@Param("fileId") long fileId);
}
