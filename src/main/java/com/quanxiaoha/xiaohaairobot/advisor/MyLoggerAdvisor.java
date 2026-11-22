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
 * <p>用 INFO 级打「进出节点」的简洁标记,和内置的 {@code SimpleLoggerAdvisor}(DEBUG 级细节)互补;多个 advisor 按 {@link #getOrder()} 排序,小者先执行。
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
