package com.quanxiaoha.xiaohaairobot.advisor;

import com.quanxiaoha.xiaohaairobot.support.ChatContentSupport;
import com.quanxiaoha.xiaohaairobot.support.StreamAnswerLogger;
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
 * 自定义 Advisor —— 打印流式对话的完整回答。
 *
 * <p>内置的 {@code SimpleLoggerAdvisor} 也能聚合整条流,但它打的是 <b>DEBUG</b> 级的
 * 整个响应对象(JSON 格式),不如本类这行 INFO 一眼就能看完。
 *
 * <p>⚠️ <b>思考链和正文分开</b>(Anthropic 协议把思考文本也放在 {@code getOutput().getText()} 里,
 * 直接拼会把一整段英文思考过程当成回答打印出来)、<b>分片打 DEBUG、完整回答打 INFO</b>、
 * <b>回答有长度上限</b>(模型偶尔吐几万字)—— 细节见 {@link StreamAnswerLogger}。
 *
 * <p><b>order = 99 的含义</b>:advisor 链按 order 升序排,order 小的在<b>外层</b>
 * (先执行、最后收到响应),order 大的在<b>内层</b>(贴着模型)。
 * 所以 99 = 离模型最近 —— 看到的是模型吐出来的原始分片,不受外层 advisor 加工影响。
 *
 * <p><b>覆盖范围</b>:只有走 ChatClient 的路径才有 advisor 链
 * ({@code /chat/completion}、{@code /v2/ai/**} 等);直连 ChatModel 的路径
 * ({@code /ai/**}、{@code /v3/ai/**}、{@code /v9/ai/**} 等)由 {@code SseChatSupport.stream()} 负责打,
 * 两边不会重复打同一份回答。
 */
public class StreamAnswerAdvisor implements CallAdvisor, StreamAdvisor {

    private static final Logger log = LoggerFactory.getLogger(StreamAnswerAdvisor.class);

    /**
     * <p>正文取 {@code getResults()} 的最后一个(Anthropic 非流式下思考 Generation 排在前面)。
     */
    @Override
    public ChatClientResponse adviseCall(ChatClientRequest request, CallAdvisorChain chain) {
        ChatClientResponse response = chain.nextCall(request);
        if (response == null || response.chatResponse() == null) {
            return response;
        }
        String answer = ChatContentSupport.extractAnswer(response.chatResponse());
        String reason = ChatContentSupport.extractFinishReason(response.chatResponse());
        StreamAnswerLogger.logComplete(answer, reason);
        return response;
    }

    @Override
    public Flux<ChatClientResponse> adviseStream(ChatClientRequest request, StreamAdvisorChain chain) {
        // ChatClientResponse 只是个壳,真正的内容在 chatResponse() 里 —— 掏出来交给聚合器
        return StreamAnswerLogger.logAnswer(chain.nextStream(request), ChatClientResponse::chatResponse);
    }

    @Override
    public int getOrder() {
        return 99;
    }

    @Override
    public String getName() {
        return this.getClass().getSimpleName();
    }
}
