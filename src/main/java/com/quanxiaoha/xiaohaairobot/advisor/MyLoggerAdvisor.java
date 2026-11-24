package com.quanxiaoha.xiaohaairobot.advisor;

import com.quanxiaoha.xiaohaairobot.support.ChatContentSupport;
import com.quanxiaoha.xiaohaairobot.support.LogSupport;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.ai.chat.client.ChatClientRequest;
import org.springframework.ai.chat.client.ChatClientResponse;
import org.springframework.ai.chat.client.advisor.api.CallAdvisor;
import org.springframework.ai.chat.client.advisor.api.CallAdvisorChain;
import org.springframework.ai.chat.client.advisor.api.StreamAdvisor;
import org.springframework.ai.chat.client.advisor.api.StreamAdvisorChain;
import org.springframework.ai.chat.messages.Message;
import org.springframework.ai.chat.prompt.ChatOptions;
import org.springframework.ai.chat.prompt.Prompt;
import reactor.core.publisher.Flux;

import java.util.List;

/**
 * 自定义日志记录 Advisor —— 同时支持 {@link CallAdvisor} 同步 和 {@link StreamAdvisor} 流式。
 *
 * <p>用 INFO 级打「进出节点」的简洁标记,和内置的 {@code SimpleLoggerAdvisor}(DEBUG 级细节)互补;
 * 多个 advisor 按 {@link #getOrder()} 排序,小者先执行。
 *
 * <p><b>只打摘要,不打整个对象</b>:请求对象里塞着完整系统提示词 + 全部历史对话,
 * 响应对象里塞着完整回答 —— 在 INFO 级直接打出来,一次请求能刷几十行,真正想看的
 * 「回答正文」反而被淹没(正文由 {@link StreamAnswerAdvisor} 单独打)。
 */
public class MyLoggerAdvisor implements CallAdvisor, StreamAdvisor {

    private static final Logger log = LoggerFactory.getLogger(MyLoggerAdvisor.class);

    /** 提问摘要在日志里最多留多少字 */
    private static final int QUESTION_ABBR = 64;

    @Override
    public ChatClientResponse adviseCall(ChatClientRequest request, CallAdvisorChain chain) {
        log.info("[MyLoggerAdvisor] >>> 请求入参(call): {}", describe(request));
        ChatClientResponse response = chain.nextCall(request);
        log.info("[MyLoggerAdvisor] <<< 请求出参(call): 回答 {} 字", answerLength(response));
        return response;
    }

    @Override
    public Flux<ChatClientResponse> adviseStream(ChatClientRequest request, StreamAdvisorChain chain) {
        log.info("[MyLoggerAdvisor] >>> 请求入参(stream): {}", describe(request));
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

    /**
     * 把请求压成一行摘要:模型名 + 消息条数 + 本轮提问。
     *
     * <p>提问取<b>最后一条用户消息</b>({@code Prompt.getUserMessage()} 就是按这个语义取的)——
     * 多轮对话里前面的提问是历史,不是这一轮问的。
     */
    private static String describe(ChatClientRequest request) {
        if (request == null || request.prompt() == null) {
            return "(空请求)";
        }
        Prompt prompt = request.prompt();
        List<Message> messages = prompt.getInstructions();
        ChatOptions options = prompt.getOptions();
        String model = (options == null) ? null : options.getModel();
        String question = prompt.getUserMessage().getText();
        return "模型=" + (model == null ? "默认" : model)
                + ", 消息数=" + messages.size()
                + ", 本轮提问='" + LogSupport.abbr(question, QUESTION_ABBR) + "'";
    }

    /** 回答的字数(拿不到就 0) */
    private static int answerLength(ChatClientResponse response) {
        if (response == null || response.chatResponse() == null) {
            return 0;
        }
        return ChatContentSupport.extractAnswer(response.chatResponse()).length();
    }
}
