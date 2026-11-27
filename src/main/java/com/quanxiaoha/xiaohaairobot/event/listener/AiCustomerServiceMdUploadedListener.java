package com.quanxiaoha.xiaohaairobot.event.listener;

import com.quanxiaoha.xiaohaairobot.config.TaskExecutorConfig;
import com.quanxiaoha.xiaohaairobot.event.AiCustomerServiceMdUploadedEvent;
import com.quanxiaoha.xiaohaairobot.service.MdVectorizeService;
import lombok.extern.slf4j.Slf4j;
import org.springframework.scheduling.annotation.Async;
import org.springframework.stereotype.Component;
import org.springframework.transaction.event.TransactionPhase;
import org.springframework.transaction.event.TransactionalEventListener;

/**
 * 「文件上传完成」事件的订阅者 —— 收到就把这个文件送去向量化。
 *
 * <p>⚠️ <b>这里只做一件事:把事件转交给 {@link MdVectorizeService}</b>。
 * 切块、调 embedding、写向量那一整套都在 service 里 —— 订阅者不碰业务,
 * 换句话说,「上传完要干什么」这件事以后要改,改 service 就行,不用动事件和发布方。
 *
 * <p>⚠️ <b>用 {@code @TransactionalEventListener(AFTER_COMMIT)} 而不是裸的 {@code @EventListener}</b>:
 * 裸的监听器在<b>发布事件的那一刻</b>就触发,而事件里带的是「刚落库的文件」——
 * 万一发布方在同一个事务里(比如以后给上传方法加了 {@code @Transactional}),
 * 监听器可能比事务提交更早跑,读库时那一行还没提交、根本看不见。
 * {@code AFTER_COMMIT} 保证「事务提交完了再处理」;
 * {@code fallbackExecution = true} 则照顾当前这种「没有事务」的情况 ——
 * 没事务时事件照常触发,不然这个事件会被直接丢掉,文件只能干等轮询。
 *
 * <p>⚠️ <b>{@code @Async} 指定线程池,不让它跑在发布方线程上</b>:
 * 向量化要调 embedding 接口(秒级到分钟级),跑在 HTTP 线程上等于让上传接口跟着卡住。
 * 池子满了就把任务丢掉(见 {@link TaskExecutorConfig} 里的拒绝策略),
 * 文件在库里还是「待处理」,轮询线程下一轮自然会把它领走 —— 事件只是快车道,不是唯一通路。
 */
@Component
@Slf4j
public class AiCustomerServiceMdUploadedListener {

    /** 向量化服务 */
    private final MdVectorizeService vectorizeService;

    public AiCustomerServiceMdUploadedListener(MdVectorizeService vectorizeService) {
        this.vectorizeService = vectorizeService;
    }

    /**
     * 收到「文件上传完成」→ 去向量化。
     *
     * @param event 上传事件
     */
    @TransactionalEventListener(phase = TransactionPhase.AFTER_COMMIT, fallbackExecution = true)
    @Async(TaskExecutorConfig.MD_VECTORIZE_EXECUTOR)
    public void onMdUploaded(AiCustomerServiceMdUploadedEvent event) {
        log.info("[md-event] 收到上传事件: id={}, 文件={}, 路径={}",
                event.mdStorageId(), event.originalFileName(), event.filePath());
        vectorizeService.vectorizeById(event.mdStorageId());
    }
}
