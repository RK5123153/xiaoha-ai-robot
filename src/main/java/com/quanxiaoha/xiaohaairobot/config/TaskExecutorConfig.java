package com.quanxiaoha.xiaohaairobot.config;

import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.scheduling.concurrent.ThreadPoolTaskExecutor;

import java.util.concurrent.ThreadPoolExecutor;

/**
 * 项目里长耗时后台任务用的线程池。
 *
 * <p><b>为什么单独一个池</b>:视频生成要轮询好几分钟(实测 154~270 秒),
 * 这种任务绝不能跑在 Tomcat 的业务线程上 —— 一路并发就把连接池占满了。
 *
 * <p><b>为什么要自己定义而不是用默认的 {@code applicationTaskExecutor}</b>:
 * Boot 默认的那个队列是无界的(默认 core=8,queue=Integer.MAX_VALUE),
 * 任务排起来不设上限,极端情况下会堆几千个「等 15 分钟」的任务;
 * 这里队列有界,满了直接拒绝,让调用方立刻收到「忙」而不是干等。
 *
 * <p><b>拒绝策略</b>:用默认的 {@link ThreadPoolExecutor.AbortPolicy}(抛异常),
 * <b>不用</b> {@code CallerRunsPolicy} —— 那会让任务跑在<b>发起请求的那个 HTTP 线程</b>上,
 * 等于把「15 分钟的轮询」搬回 Tomcat 线程池,正好和这个池要解决的问题相反。
 */
@Configuration
public class TaskExecutorConfig {

    /**
     * 视频轮询用的线程池。
     *
     * <p>core=4 / max=16 / queue=32:够撑住正常并发,又不至于让机器被长任务压垮。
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
