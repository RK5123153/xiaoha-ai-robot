package com.quanxiaoha.xiaohaairobot.support;

import org.springframework.ai.chat.model.ChatModel;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.prompt.Prompt;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;
import reactor.core.publisher.Flux;

import java.io.IOException;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;

/**
 * 把模型流统一转成 SSE 事件 —— 三条对话路径(/ai、/v2/ai、/v3/ai)共用同一套协议。
 *
 * <p><b>事件分流约定</b>(前端零改动即可正常工作):
 * <ul>
 *   <li>正文   → {@code event: message},浏览器 {@code EventSource.onmessage} 自动收到,渲染进气泡</li>
 *   <li>思考链 → {@code event: thinking},只有显式 {@code addEventListener('thinking', ...)} 才收得到;
 *       不监听就自动忽略,不会污染气泡</li>
 *   <li>错误   → {@code event: error},模型没吐出正文时(如思考链把 max_tokens 吃光)补发,
 *       data 是中文原因说明;前端 {@code addEventListener('error', ...)} 可选监听</li>
 * </ul>
 *
 * <p><b>data 的格式是 JSON 信封</b>:{@code {"v":"分片原文"}}(见 {@link StreamPayload})。
 *
 * <p><b>为什么抽出来</b>:三条路径的流式处理逻辑本来是各写一份,改一处忘另一处就会漂移
 * (项目里已经吃过一次亏:思考链分流、max_tokens 兜底提示都是复制粘贴的)。
 * 现在只有这一份实现,三条路径的行为天然一致。
 */
public final class SseChatSupport {

    private static final org.slf4j.Logger logger =
            org.slf4j.LoggerFactory.getLogger(SseChatSupport.class);

    private SseChatSupport() {
    }

    /**
     * 「建 emitter + 订阅模型流」一步到位 —— 8 条对话路径都这么用。
     *
     * <p>抽出来的原因:每条路径原来都写一遍
     * {@code new SseEmitter(timeout)} + {@code pump(chatModel.stream(prompt), emitter, …)},
     * 只有超时值和两个回调不一样。样板重复 8 份,改一处行为要改 8 处。
     *
     * @param chatModel 模型
     * @param prompt    本次请求
     * @param timeoutMs SSE 超时(毫秒)
     * @param onAnswer  流正常结束且有正文时的回调(参数是完整正文)
     * @param onEmpty   流正常结束但没有正文时的回调(参数是结束原因)
     * @return 已经开跑的 emitter
     */
    public static SseEmitter stream(ChatModel chatModel, Prompt prompt, long timeoutMs,
                                    Consumer<String> onAnswer, Consumer<String> onEmpty) {
        SseEmitter emitter = new SseEmitter(timeoutMs);
        pump(chatModel.stream(prompt), emitter, onAnswer, onEmpty);
        return emitter;
    }

    /**
     * 订阅模型流并把分片推给浏览器。
     *
     * <p>调用方负责创建 emitter 并设置超时;本方法只管「订阅 + 发事件 + 收尾」。
     *
     * @param flux      模型流(由 {@code chatModel.stream(prompt)} 得到的)
     * @param emitter   要往哪个 emitter 上推
     * @param onAnswer  流正常结束<b>且有正文</b>时的回调,参数是拼好的完整正文
     *                  (用于写回聊天记忆之类;<b>思考链不会进来</b>)
     * @param onEmpty   流正常结束但<b>一条正文都没有</b>时的回调,参数是结束原因
     *                  (可能是 null,表示模型没给 finish_reason)
     */
    public static void pump(Flux<ChatResponse> flux,
                            SseEmitter emitter,
                            Consumer<String> onAnswer,
                            Consumer<String> onEmpty) {
        // 只累积正文,用来判断「模型是不是压根没吐正文」
        StringBuilder body = new StringBuilder();
        // 记下模型的结束原因(max_tokens 截断时能定位问题)
        AtomicReference<String> finishReason = new AtomicReference<>();

        flux.doOnNext(cr -> {
                    String fr = ChatContentSupport.extractFinishReason(cr);
                    if (fr != null) {
                        finishReason.set(fr);
                    }
                })
                .mapNotNull(ChatContentSupport::extractChunk)
                .subscribe(
                        chunk -> {
                            try {
                                if (!chunk.thinking()) {
                                    body.append(chunk.text());
                                }
                                // 正文 → event: message(EventSource.onmessage 自动收到)
                                // 思考 → event: thinking(需前端显式监听,否则自动忽略)
                                emitter.send(SseEmitter.event()
                                        .name(chunk.thinking() ? "thinking" : "message")
                                        // ⚠️ 同上:包成 JSON 信封后不要再补前置空格,
                                        //    补了会变成正文里真的多一个空格。
                                        //    原因见 StreamPayload 的类注释。
                                        .data(StreamPayload.envelope(chunk.text())));
                            } catch (IOException e) {
                                // 客户端断开时这里会抛,完成 emitter 让资源释放
                                emitter.completeWithError(e);
                            }
                        },
                        // 流异常 → 告诉浏览器出错了(此时不写回记忆,避免落盘半截内容)
                        emitter::completeWithError,
                        () -> {
                            String answer = body.toString();
                            // 一条正文分片都没有 = 思考链吃光了 max_tokens(stop_reason=max_tokens)。
                            // 补发一个 error 事件说明原因,前端可以据此提示用户,而不是显示空气泡。
                            if (answer.isBlank()) {
                                String reason = finishReason.get();
                                String tip = ChatContentSupport.emptyAnswerTip(reason);
                                try {
                                    emitter.send(SseEmitter.event().name("error")
                                            .data(StreamPayload.envelope(tip)));
                                } catch (IOException e) {
                                    // 客户端已经断开,忽略
                                }
                                if (onEmpty != null) {
                                    onEmpty.accept(reason);
                                }
                                emitter.complete();
                                return;
                            }
                            if (onAnswer != null) {
                                onAnswer.accept(answer);
                            }
                            emitter.complete();
                        }
                );
    }
}
