package com.quanxiaoha.xiaohaairobot.advisor;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.ai.chat.client.ChatClientRequest;
import org.springframework.ai.chat.client.ChatClientResponse;
import org.springframework.ai.chat.client.advisor.api.CallAdvisor;
import org.springframework.ai.chat.client.advisor.api.CallAdvisorChain;
import org.springframework.ai.chat.client.advisor.api.StreamAdvisor;
import org.springframework.ai.chat.client.advisor.api.StreamAdvisorChain;
import reactor.core.publisher.Flux;

/**
 * 自定义日志记录 Advisor —— 同时支持 {@link CallAdvisor} 同步 和 {@link StreamAdvisor} 流式。
 *
 * <p>Spring AI Advisor 的工作链路:
 * <pre>
 *   请求 → advisor.before → ChatModel.call/stream → advisor.after → 业务返回
 * </pre>
 * 多个 advisor 通过 {@link #getOrder()} 决定顺序,小者先执行。
 *
 * <p>为什么不直接用 Spring AI 内置的 {@code SimpleLoggerAdvisor}?
 * <ul>
 *   <li>SimpleLoggerAdvisor 只在 yml 配 DEBUG 后才有详细输出,且对流式 chunk 也打 debug(量大)</li>
 *   <li>本 Advisor 用 INFO 级,打"进出节点"的简洁标记,方便跟 SimpleLoggerAdvisor 互补:
 *     一个管概览(本类)、一个管细节(内置)</li>
 *   <li>本 Advisor 同时实现两个接口,sync / stream 都有"开始 / 结束"日志可看,便于排查卡住/超时</li>
 * </ul>
 */
public class MyLoggerAdvisor implements CallAdvisor, StreamAdvisor {

    private static final Logger log = LoggerFactory.getLogger(MyLoggerAdvisor.class);

    @Override
    public ChatClientResponse adviseCall(ChatClientRequest request, CallAdvisorChain chain) {
        log.info("[MyLoggerAdvisor] >>> 请求入参(call): {}", request);
        ChatClientResponse response = chain.nextCall(request);
        log.info("[MyLoggerAdvisor] <<< 请求出参(call): {}", response);
        return response;
    }

    @Override
    public Flux<ChatClientResponse> adviseStream(ChatClientRequest request, StreamAdvisorChain chain) {
        log.info("[MyLoggerAdvisor] >>> 请求入参(stream): {}", request);
        return chain.nextStream(request)
                .doOnSubscribe(s -> log.info("[MyLoggerAdvisor] --- stream 开始订阅 ---"))
                .doOnComplete(() -> log.info("[MyLoggerAdvisor] <<< stream 全部 chunk 出参完毕"))
                .doOnError(e -> log.error("[MyLoggerAdvisor] !! stream 中断", e));
    }

    @Override
    public int getOrder() {
        // SimpleLoggerAdvisor 默认 0,本 advisor 后执行,在它后面再打一层"节点"日志
        return 1;
    }

    @Override
    public String getName() {
        return this.getClass().getSimpleName();
    }
}
