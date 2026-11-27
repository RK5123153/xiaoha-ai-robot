package com.quanxiaoha.xiaohaairobot.config;

import lombok.extern.slf4j.Slf4j;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.scheduling.concurrent.ThreadPoolTaskExecutor;

import java.util.concurrent.ThreadPoolExecutor;

/**
 * 项目里的后台线程池 —— 长耗时的活儿(视频轮询、向量化)绝不能占住 Tomcat 业务线程。
 *
 * <p>⚠️ 两个池子的拒绝策略不一样,别抄错:
 * <ul>
 *   <li>{@code videoPollExecutor}:{@link ThreadPoolExecutor.AbortPolicy} —— 满了就让调用方立刻收到「忙」;</li>
 *   <li>{@code mdVectorizeExecutor}:记日志 + 丢弃 —— 满了也不该把发布方(可能是 HTTP 线程)拖下水。</li>
 * </ul>
 */
@Configuration
@Slf4j
public class TaskExecutorConfig {

    /** 向量化线程池的 bean 名 —— {@code @Async} 靠它指定用哪个池 */
    public static final String MD_VECTORIZE_EXECUTOR = "mdVectorizeExecutor";

    /**
     * 视频轮询用的线程池(core=4 / max=16 / queue=32):够撑住正常并发,又不至于让机器被长任务压垮。
     */
    @Bean("videoPollExecutor")
    public ThreadPoolTaskExecutor videoPollExecutor() {
        ThreadPoolTaskExecutor executor = new ThreadPoolTaskExecutor();
        executor.setCorePoolSize(4);
        executor.setMaxPoolSize(16);
        executor.setQueueCapacity(32);
        executor.setThreadNamePrefix("video-poll-");
        executor.setRejectedExecutionHandler(new ThreadPoolExecutor.AbortPolicy());
        // 优雅停机:等正在跑的任务结束(最多等 30 秒),别把轮询线程硬杀
        executor.setWaitForTasksToCompleteOnShutdown(true);
        executor.setAwaitTerminationSeconds(30);
        executor.initialize();
        return executor;
    }

    /**
     * 「文件上传 → 向量化」事件处理用的线程池(core=2 / max=4 / queue=16)。
     *
     * <p>⚠️ <b>拒绝策略不能照抄教程里的 {@code CallerRunsPolicy}</b>:
     * {@code CallerRunsPolicy} 会把被拒的任务搬回<b>调用线程</b>去跑 —— 这里就是发事件的 HTTP 线程,
     * 于是上传请求被向量化(调 embedding 接口,秒级到分钟级)卡住,轻则响应变慢,重则直接超时。
     *
     * <p>改成「记日志 + 丢弃」:文件在库里还是「待处理」,轮询线程下一轮自然会把它领走 ——
     * 事件只是<b>快车道</b>(把等待从 15 秒压到几乎为零),不是唯一通路。丢一个事件不会丢一份文件。
     *
     * <p>core=2 / max=4:一次向量化只吃一个线程,四五个并行够用了;
     * 队列 16 个位置,突发上传不至于立刻被拒。
     */
    @Bean(MD_VECTORIZE_EXECUTOR)
    public ThreadPoolTaskExecutor mdVectorizeExecutor() {
        ThreadPoolTaskExecutor executor = new ThreadPoolTaskExecutor();
        executor.setCorePoolSize(2);
        executor.setMaxPoolSize(4);
        executor.setQueueCapacity(16);
        executor.setThreadNamePrefix("md-vectorize-");
        executor.setRejectedExecutionHandler((task, pool) ->
                log.warn("[md-vectorize] 线程池满了(核心 {}/最大 {}/队列 {}),事件任务被丢弃 —— "
                                + "文件在库里还是「待处理」,轮询线程会兜底",
                        pool.getCorePoolSize(), pool.getMaximumPoolSize(), pool.getQueue().size()));
        executor.setWaitForTasksToCompleteOnShutdown(true);
        executor.setAwaitTerminationSeconds(30);
        executor.initialize();
        return executor;
    }
}
