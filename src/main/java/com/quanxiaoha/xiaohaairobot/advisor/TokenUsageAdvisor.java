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
import org.springframework.ai.chat.model.Generation;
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
        warnIfTruncated("call", response);
        return response;
    }

    @Override
    public Flux<ChatClientResponse> adviseStream(ChatClientRequest request, StreamAdvisorChain chain) {
        // 流式响应每个 chunk 都有 ChatResponseMetadata,但 token 计数只在最后 chunk 才填全;
        // 中间 chunk 的 usage.getPromptTokens() / getCompletionTokens() 都是 0。
        // 做法:doOnNext 只更新缓存(AtomicReference),不在中间 chunk 打日志;
        //      doOnComplete 时读最后一次的值,打一条最终日志。
        AtomicReference<Usage> lastUsage = new AtomicReference<>();
        // 结束原因同理:只有最后一个 chunk 才有 max_tokens / end_turn
        AtomicReference<String> finishReason = new AtomicReference<>();
        return chain.nextStream(request)
                .doOnNext(cr -> {
                    // 仅缓存,不打印
                    Usage u = extractUsage(cr);
                    if (u != null) lastUsage.set(u);
                    String fr = extractFinishReason(cr);
                    if (fr != null) finishReason.set(fr);
                })
                .doOnComplete(() -> {
                    Usage u = lastUsage.get();
                    if (u == null) {
                        log.info("[TokenUsage] stream 完成(无 token 元数据,可能是 provider 没回传 usage)");
                    } else {
                        log.info("[TokenUsage] [stream] prompt={} completion={} total={}",
                                u.getPromptTokens(),
                                u.getCompletionTokens(),
                                u.getTotalTokens());
                    }
                    if ("max_tokens".equalsIgnoreCase(finishReason.get())) {
                        log.warn("[TokenUsage] 模型输出被 max_tokens 截断 —— "
                                + "思考链可能吃光了输出预算,正文很可能是空的。"
                                + "调大 app.models.<provider>.max-tokens 或调小 thinking-budget-tokens。");
                    }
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
     * 输出被 max_tokens 截断时打 WARN。
     *
     * <p>这是「答不出来」最常见的原因:思考链把 max_tokens(思考+正文的总预算)吃光,
     * 模型以 stop_reason=max_tokens 结束,响应里只有思考内容、没有正文。
     */
    private void warnIfTruncated(String callType, ChatClientResponse response) {
        String reason = extractFinishReason(response);
        if ("max_tokens".equalsIgnoreCase(reason)) {
            log.warn("[TokenUsage] [{}] 模型输出被 max_tokens 截断,正文很可能是空的。"
                    + "调大 app.models.<provider>.max-tokens 或调小 thinking-budget-tokens。", callType);
        }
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

    /** 取模型的结束原因(stop_reason):end_turn / max_tokens …… 拿不到返回 null */
    private static String extractFinishReason(ChatClientResponse cr) {
        if (cr == null || cr.chatResponse() == null) return null;
        Generation gen = cr.chatResponse().getResult();
        if (gen == null || gen.getMetadata() == null) return null;
        String reason = gen.getMetadata().getFinishReason();
        return (reason == null || reason.isBlank()) ? null : reason;
    }
}
