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
 * 自定义 Advisor —— 打印流式对话的完整回答(教程里的 {@code CustomStreamLoggerAdvisor})。
 *
 * <p>内置的 {@code SimpleLoggerAdvisor} 也能聚合整条流,但它打的是 <b>DEBUG</b> 级的
 * 整个响应对象(JSON 格式),开发环境以下面这行 INFO 一眼就能看完:
 *
 * <pre>
 * [StreamAnswer] ===== AI 完整回答开始(共 1234 字,finishReason=end_turn)=====
 * …模型回答原文…
 * [StreamAnswer] ===== AI 完整回答结束 =====
 * </pre>
 *
 * <p><b>和教程版本的三个差别</b>(都是本项目实际踩到的坑,细节见 {@link StreamAnswerLogger}):
 * <ol>
 *   <li>思考链和正文分开 —— Anthropic 协议把思考文本也放在 {@code getOutput().getText()} 里,
 *       直接拼会把一整段英文思考过程当成回答打印出来;</li>
 *   <li>分片打 DEBUG、完整回答打 INFO —— 逐片打 INFO 会把控制台刷爆;</li>
 *   <li>回答有长度上限 —— 模型偶尔吐几万字,不截断日志文件会被单条记录撑爆。</li>
 * </ol>
 *
 * <p><b>order = 99 的含义</b>:Spring AI 的 advisor 链按 order 升序排,order 小的在<b>外层</b>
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
     * 同步调用:一次性拿回完整响应,直接打印正文。
     *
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

    /**
     * 流式调用:逐块收集,流结束时打印完整回答。
     */
    @Override
    public Flux<ChatClientResponse> adviseStream(ChatClientRequest request, StreamAdvisorChain chain) {
        // ChatClientResponse 只是个壳,真正的内容在 chatResponse() 里 —— 掏出来交给聚合器
        return StreamAnswerLogger.logAnswer(chain.nextStream(request), ChatClientResponse::chatResponse);
    }

    @Override
    public int getOrder() {
        // 99 = 排在链的最内层,贴着模型 —— 看到的是模型吐出来的原始分片
        return 99;
    }

    @Override
    public String getName() {
        return this.getClass().getSimpleName();
    }
}
