package com.quanxiaoha.xiaohaairobot.advisor;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.ai.chat.client.ChatClientRequest;
import org.springframework.ai.chat.client.ChatClientResponse;
import org.springframework.ai.chat.client.advisor.api.CallAdvisor;
import org.springframework.ai.chat.client.advisor.api.CallAdvisorChain;
import org.springframework.ai.chat.client.advisor.api.StreamAdvisor;
import org.springframework.ai.chat.client.advisor.api.StreamAdvisorChain;
import org.springframework.ai.chat.metadata.ChatResponseMetadata;
import org.springframework.ai.chat.metadata.Usage;
import reactor.core.publisher.Flux;

import java.util.concurrent.atomic.AtomicReference;

/**
 * Token 用量记录 Advisor —— 同步/流式两种调用都打 INFO 日志。
 *
 * <p>流式路径用 {@link AtomicReference} 缓存最后一次的 Usage,流完成时统一打印,
 * 避免每个 chunk 都打一行(中间 chunk 的 usage 字段全是 0,打出来纯粹是噪声)。
 *
 * <p>想做更多(按 chatId 累计、按小时聚合、限流)都在此基础上加。
 * Spring 6 + Micrometer 也有 ChatModelObservationConvention 自动埋点,
 * 想"运维"风格可以接 Actuator + Prometheus,这里只做最朴素的日志记录。
 */
public class TokenUsageAdvisor implements CallAdvisor, StreamAdvisor {

    private static final Logger log = LoggerFactory.getLogger(TokenUsageAdvisor.class);

    @Override
    public ChatClientResponse adviseCall(ChatClientRequest request, CallAdvisorChain chain) {
        ChatClientResponse response = chain.nextCall(request);
        logUsage("call", response);
        return response;
    }

    @Override
    public Flux<ChatClientResponse> adviseStream(ChatClientRequest request, StreamAdvisorChain chain) {
        // 流式响应每个 chunk 都有 ChatResponseMetadata,但 token 计数只在最后 chunk 才填全;
        // 中间 chunk 的 usage.getPromptTokens() / getCompletionTokens() 都是 0。
        // 做法:doOnNext 只更新缓存(AtomicReference),不在中间 chunk 打日志;
        //      doOnComplete 时读最后一次的值,打一条最终日志。
        AtomicReference<Usage> lastUsage = new AtomicReference<>();
        return chain.nextStream(request)
                .doOnNext(cr -> {
                    // 仅缓存,不打印
                    Usage u = extractUsage(cr);
                    if (u != null) lastUsage.set(u);
                })
                .doOnComplete(() -> {
                    Usage u = lastUsage.get();
                    if (u == null) {
                        log.info("[TokenUsage] stream 完成(无 token 元数据,可能是 provider 没回传 usage)");
                        return;
                    }
                    log.info("[TokenUsage] [stream] prompt={} completion={} total={}",
                            u.getPromptTokens(),
                            u.getCompletionTokens(),
                            u.getTotalTokens());
                    log.info("[TokenUsage] stream 完成");
                });
    }

    @Override
    public int getOrder() {
        // 0 = 最早执行,放在所有其他 advisor 之前 —— 单纯记录,不改内容
        return 0;
    }

    @Override
    public String getName() {
        return this.getClass().getSimpleName();
    }

    private void logUsage(String callType, ChatClientResponse response) {
        Usage usage = extractUsage(response);
        if (usage == null) {
            log.debug("[TokenUsage] {} 响应无 usage 元数据(部分 provider 不返回)", callType);
            return;
        }
        log.info("[TokenUsage] [{}] prompt={} completion={} total={}",
                callType,
                usage.getPromptTokens(),
                usage.getCompletionTokens(),
                usage.getTotalTokens());
    }

    /**
     * 从 ChatClientResponse 安全取出 Usage。
     * 链路: ChatClientResponse.chatResponse() → ChatResponse.getMetadata() → ChatResponseMetadata.getUsage()
     * 任何一环为 null 都返回 null,不抛。中间 chunk 也会调到这里,只是返回的 Usage 字段是 0。
     */
    private static Usage extractUsage(ChatClientResponse cr) {
        if (cr == null) return null;
        if (cr.chatResponse() == null) return null;
        ChatResponseMetadata meta = cr.chatResponse().getMetadata();
        if (meta == null) return null;
        return meta.getUsage();
    }
}
