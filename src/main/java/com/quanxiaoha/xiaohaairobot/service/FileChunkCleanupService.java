package com.quanxiaoha.xiaohaairobot.service;

import com.quanxiaoha.xiaohaairobot.config.CustomerServiceProperties;
import com.quanxiaoha.xiaohaairobot.domain.dos.AiCustomerServiceFileStorageDO;
import com.quanxiaoha.xiaohaairobot.domain.mapper.AiCustomerServiceFileStorageMapper;
import com.quanxiaoha.xiaohaairobot.domain.mapper.FileChunkInfoMapper;
import com.quanxiaoha.xiaohaairobot.support.FileChunkStore;
import lombok.extern.slf4j.Slf4j;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;

import java.util.HashSet;
import java.util.List;
import java.util.Set;

/**
 * 过期上传会话的清理 —— 把没人管的碎片回收掉。
 *
 * <p>⚠️ <b>为什么非清理不可</b>:表上有唯一索引
 * {@code uk_file_storage_active_md5}(同一个 (文件 MD5, 知识库) 只允许一条<b>活跃</b>会话,
 * 活跃 = 状态在「上传中 / 待处理」里)。一个传了一半就再也没回来的会话会一直占着这个位置 ——
 * 用户过两天想重传同一份文件,后端建不出新会话(直接撞唯一索引),整个上传流程卡死。
 *
 * <p>⚠️ <b>过期的标准是 {@code expire_time},不是「多久没动静」</b>:
 * 每次传片都会把过期时间往后推(见 {@code AiCustomerServiceFileStorageMapper#extendExpire}),
 * 所以「正在传的东西」不会被动到;真正被清掉的是「传了一半、然后人就没影了」的。
 *
 * <p>⚠️ <b>清理只删碎片,不碰知识库里的文件</b>:会话只是「一次上传」的痕迹,
 * 合并成功后知识库里的文件记录是另一张表的事(靠 {@code md_storage_id} 关联)。
 */
@Service
@Slf4j
public class FileChunkCleanupService {

    /** 一轮最多清理几个会话 —— 别一次扫太多,把磁盘 IO 打满 */
    private static final int CLEANUP_BATCH_SIZE = 100;

    /** 上传会话 Mapper */
    private final AiCustomerServiceFileStorageMapper fileStorageMapper;

    /** 分片信息 Mapper */
    private final FileChunkInfoMapper chunkInfoMapper;

    /** 分片落盘仓库 */
    private final FileChunkStore chunkStore;

    /**
     * 孤儿目录的宽限期(毫秒)—— 最近这么长时间内被动过的目录不动。
     *
     * <p>⚠️ <b>为什么要有宽限期</b>:会话行是在事务里写的,分片文件是在事务提交<b>之前</b>落盘的 ——
     * 那一刻目录已经存在、行还没提交,扫目录时查不到这行,会被误判成孤儿。
     * 传一片就刷新一次目录的 mtime,所以「mtime 很旧」= 「真的没人管了」。
     */
    private final long orphanGraceMillis;

    public FileChunkCleanupService(AiCustomerServiceFileStorageMapper fileStorageMapper,
                                   FileChunkInfoMapper chunkInfoMapper,
                                   FileChunkStore chunkStore,
                                   CustomerServiceProperties properties) {
        this.fileStorageMapper = fileStorageMapper;
        this.chunkInfoMapper = chunkInfoMapper;
        this.chunkStore = chunkStore;
        this.orphanGraceMillis = properties.getChunkOrphanGraceMinutes() * 60_000L;
    }

    /**
     * 定时清理:过期的会话 + 没人要的孤儿分片目录。
     *
     * <p>⚠️ <b>失败只记 WARN,不往外抛</b>:定时任务抛异常会被 Spring 记成一次任务失败,
     * 后面的调度还继续,但日志里会是一堆看不懂的堆栈。清理本来就是尽力而为的活 ——
     * 这一轮没清掉,下一轮还在。
     */
    @Scheduled(fixedDelayString = "${app.customer-service.chunk-cleanup-interval-ms:600000}",
            initialDelayString = "${app.customer-service.chunk-cleanup-interval-ms:600000}")
    public void cleanup() {
        try {
            int cleaned = cleanupExpired(CLEANUP_BATCH_SIZE);
            if (cleaned > 0) {
                log.info("[chunk-cleanup] 清理了 {} 个过期的上传会话", cleaned);
            }
        } catch (RuntimeException e) {
            log.warn("[chunk-cleanup] 清理过期会话失败:{}", e.getMessage());
        }
        try {
            int orphans = cleanupOrphanDirs(orphanGraceMillis);
            if (orphans > 0) {
                log.info("[chunk-cleanup] 清理了 {} 个没人要的分片目录", orphans);
            }
        } catch (RuntimeException e) {
            log.warn("[chunk-cleanup] 清理孤儿分片目录失败:{}", e.getMessage());
        }
    }

    /**
     * 清理过期的上传会话 —— 删分片文件 + 分片记录 + 会话行。
     *
     * @param limit 一轮最多清几个
     * @return 清掉了几个
     */
    public int cleanupExpired(int limit) {
        List<AiCustomerServiceFileStorageDO> expired = fileStorageMapper.selectExpired(limit);
        int cleaned = 0;
        for (AiCustomerServiceFileStorageDO session : expired) {
            try {
                // ⚠️ 顺序:先删磁盘上的碎片,再删库里的行。
                //    反过来(先删行)的话,这一轮崩在中间,磁盘上的碎片就成了没人认领的孤儿 ——
                //    而库里的行已经没了,下一轮再也找不到它。
                chunkStore.deleteSession(session.getUploadId());
                chunkInfoMapper.deleteByFileId(session.getId());
                if (fileStorageMapper.deleteById(session.getId()) > 0) {
                    cleaned++;
                }
            } catch (RuntimeException e) {
                // ⚠️ 一个会话清理失败不能拖垮整轮 —— 记一条,接着清下一个
                log.warn("[chunk-cleanup] 清理会话 {} 失败:{}", session.getId(), e.getMessage());
            }
        }
        return cleaned;
    }

    /**
     * 清理「没人要的分片目录」—— <b>磁盘上有、库里没背书的目录</b>。
     *
     * <p>⚠️ <b>为什么需要这一趟</b>:清理过期会话时是「先删文件、再删行」,
     * 可要是删文件那一步失败了呢(Windows 上文件正被打开就删不掉)——
     * 行删了,文件还在,就成了没人认领的孤儿;事务回滚(会话行没提交、分片文件已落盘)也是同一个下场。
     * 只靠「按会话行清理」是<b>清不干净</b>的:库里没那行了,谁也找不到那些文件。
     *
     * <p>⚠️ <b>判据是「库里没有活着的会话背书它」</b>:
     * 目录名就是 upload_id,拿它跟库里「还活着的会话」对一下,对不上的就是孤儿。
     * 合并完成的会话(status=已完成)、已过期的会话,它们的目录都是垃圾 —— 一并清掉。
     *
     * <p>⚠️ <b>「最近动过的目录」先放过</b>:会话行是在事务里写的,分片文件是在事务提交<b>之前</b>
     * 落盘的 —— 那一刻目录已经存在、行还没提交,扫目录的时候查不到这行,会被误判成孤儿。
     * 用目录的修改时间兜一道:最近被动过的目录等下一轮再说。
     *
     * @param graceMillis 宽限期:最近这么长时间内被动过的目录不动(毫秒)
     * @return 清掉了几个
     */
    public int cleanupOrphanDirs(long graceMillis) {
        Set<String> live = new HashSet<>(fileStorageMapper.selectLiveUploadIds());
        int removed = 0;
        for (String uploadId : chunkStore.listSessionIds()) {
            if (live.contains(uploadId)) {
                // 库里还有活着的会话背书它 —— 别动
                continue;
            }
            long modified = chunkStore.lastModified(uploadId);
            if (modified > 0 && System.currentTimeMillis() - modified < graceMillis) {
                // ⚠️ 最近刚动过:可能是一个正在进行的上传(会话行还没提交)—— 放过它
                continue;
            }
            chunkStore.deleteSession(uploadId);
            removed++;
        }
        return removed;
    }
}
