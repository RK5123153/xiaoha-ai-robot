package com.quanxiaoha.xiaohaairobot.service;

import com.quanxiaoha.xiaohaairobot.domain.mapper.AiCustomerServiceFileStorageMapper;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

/**
 * 文件上传会话的「独立事务」操作 —— 那些<b>必须在外层事务回滚之后依然留下痕迹</b>的写入。
 *
 * <p>⚠️ <b>为什么要单独开一个事务</b>:合并失败时,业务层要先把这次上传标记成「失败」,
 * 然后再把失败原因抛给前端。而那个抛出<b>会让外层事务整个回滚</b> ——
 * 「标记失败」这个 UPDATE 也在同一个事务里,于是<b>连同失败记录一起被回滚掉了</b>:
 * <ul>
 *   <li>会话的状态还停在「上传中」→ 它一直占着唯一索引
 *       {@code uk_file_storage_active_md5} 的坑位 → <b>同一份文件再也传不上去</b>
 *       (要等 24 小时过期 + 清理任务跑完);</li>
 *   <li>前端查不到失败原因,只看到「校验不通过」,不知道该重传还是该换文件。</li>
 * </ul>
 * 把这次写入放进一个<b>独立事务</b>({@code REQUIRES_NEW}),它就先提交了,
 * 外层事务回滚也回不掉它 —— 失败记录稳稳留下。
 *
 * <p>⚠️ <b>它自己不能被外层事务「带着走」</b>:所以必须通过 Spring 代理调用
 * (别的 bean 注入它),不能在自己身上直接调自己的方法
 * (那样走的是原始对象,代理不生效,传播行为也就没了)。
 */
@Service
@Slf4j
public class FileUploadTxService {

    /** 上传会话 Mapper */
    private final AiCustomerServiceFileStorageMapper fileStorageMapper;

    public FileUploadTxService(AiCustomerServiceFileStorageMapper fileStorageMapper) {
        this.fileStorageMapper = fileStorageMapper;
    }

    /**
     * 把上传会话标记成「失败」—— <b>独立事务,不受外层回滚影响</b>。
     *
     * <p>⚠️ <b>调用前必须确认外层事务没有锁住这一行</b>:独立事务用的是另一条连接,
     * 如果外层事务正好持有这一行的行锁,这里就会一直等它放锁(而外层又在等这里返回)——
     * 变成互相等待。当前只有「合并后校验不通过」这一条路径会调它,
     * 而那条路径上外层事务只做过 SELECT(没锁行),所以不会打架。
     * <b>以后要在这条路径上加写操作的话,先把这里的调用挪到写操作之前。</b>
     *
     * @param fileId   上传会话 ID
     * @param status   状态码(失败)
     * @param errorMsg 失败原因
     */
    @Transactional(propagation = Propagation.REQUIRES_NEW, rollbackFor = Exception.class)
    public void markFailed(long fileId, int status, String errorMsg) {
        int affected = fileStorageMapper.markFailed(fileId, status, errorMsg);
        if (affected == 0) {
            // ⚠️ 会话行已经不在了(被清理任务删了?)—— 记一条,不用当异常:
            //    失败原因记不下来,也不影响别的流程
            log.warn("[upload-tx] 标记失败时找不到会话行:id={}", fileId);
            return;
        }
        log.info("[upload-tx] 已标记上传失败:id={} 原因={}", fileId, errorMsg);
    }
}
