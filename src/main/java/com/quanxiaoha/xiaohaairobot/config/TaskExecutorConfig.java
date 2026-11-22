package com.quanxiaoha.xiaohaairobot.config;

import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.scheduling.concurrent.ThreadPoolTaskExecutor;

import java.util.concurrent.ThreadPoolExecutor;

/**
 * 项目里长耗时后台任务(视频轮询)用的线程池 —— 绝不能占住 Tomcat 业务线程。
 *
 * <p>队列有界(Boot 默认的 {@code applicationTaskExecutor} 队列无界),满了直接拒绝,让调用方立刻收到「忙」;
 * 拒绝策略用 {@link ThreadPoolExecutor.AbortPolicy} 而非 {@code CallerRunsPolicy},后者会把任务搬回 HTTP 线程。
 */
@Configuration
public class TaskExecutorConfig {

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
}
