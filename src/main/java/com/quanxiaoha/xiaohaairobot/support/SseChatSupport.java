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
 * 把模型流统一转成 SSE 事件 —— 全部对话路径共用同一套协议。
 *
 * <p><b>事件分流约定</b>:正文 → {@code event: message}(EventSource.onmessage 自动收到);思考链 → {@code event: thinking}(需显式 addEventListener,不监听就忽略);错误 → {@code event: error}。data 是 JSON 信封 {@code {"v":"分片原文"}}(见 {@link StreamPayload})。
 *
 * <p>⚠️ <b>失败也走 SSE 协议</b>:模型报错、上游挂了、连接断了 —— 一律补发一个 {@code event: error}
 * 再正常收尾,而不是把异常抛回容器。抛回去的话,前端要么收到一个 500 的 JSON 体
 * (在 SSE 的解析器里读不到),要么只看到一段被截断的流 —— 两种都看不出「到底哪错了」。
 */
public final class SseChatSupport {

    private SseChatSupport() {
    }

    /**
     * 「建 emitter + 订阅模型流」一步到位 —— 直连 ChatModel 的路径都这么用。
     *
     * <p>⚠️ 「完整回答」的日志打在<b>这一层</b>:直连 ChatModel 的路径没有 advisor 链,
     * 没有别的地方能聚合分片了(走 ChatClient 的路径由 {@code StreamAnswerAdvisor} 打,
     * 两边不会重复打同一份回答)。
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
        pump(StreamAnswerLogger.logAnswer(chatModel.stream(prompt)), emitter, onAnswer, onEmpty);
        return emitter;
    }

    /**
     * 订阅模型流并把分片推给浏览器。
     *
     * <p>调用方负责创建 emitter 并设置超时;本方法只管「订阅 + 发事件 + 收尾」。
     *
     * @param flux      模型流(由 {@code chatModel.stream(prompt)} 得到的)
     * @param emitter   要往哪个 emitter 上推
     * @param onAnswer  流正常结束<b>且有正文</b>时的回调,参数是拼好的完整正文(思考链不会进来)
     * @param onEmpty   流正常结束但<b>一条正文都没有</b>时的回调,参数是结束原因(可能为 null)
     */
    public static void pump(Flux<ChatResponse> flux,
                            SseEmitter emitter,
                            Consumer<String> onAnswer,
                            Consumer<String> onEmpty) {
        pump(flux, emitter, onAnswer, onEmpty, null);
    }

    /**
     * 订阅模型流并把分片推给浏览器 —— 多带一个「出错了」的回调。
     *
     * <p>流异常时(上游 500 / 连接断了)既没有正文也没有结束原因,前两个回调都不会被调用;
     * 需要知道「这一轮失败了」的调用方用这个重载(比如把失败的对话记进数据库)。
     *
     * <p>⚠️ 这一层<b>不</b>打印完整回答:调用方传进来的流有两种来路 ——
     * 直连 ChatModel 的(本类 {@code stream()} 内部,那一层已经打了)、
     * 走 ChatClient 的({@code StreamAnswerAdvisor} 在 advisor 链里打了)。
     * 谁构造流谁负责打,这里再打一遍就是同一份回答打两次。
     *
     * @param flux      模型流
     * @param emitter   要往哪个 emitter 上推
     * @param onAnswer  流正常结束且有正文时的回调
     * @param onEmpty   流正常结束但没有正文时的回调
     * @param onError   流异常时的回调(可为 null)
     */
    public static void pump(Flux<ChatResponse> flux,
                            SseEmitter emitter,
                            Consumer<String> onAnswer,
                            Consumer<String> onEmpty,
                            Consumer<Throwable> onError) {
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
                                // 正文 → event: message;思考 → event: thinking(需前端显式监听,否则自动忽略)
                                emitter.send(SseEmitter.event()
                                        .name(chunk.thinking() ? "thinking" : "message")
                                        // ⚠️ 包成 JSON 信封后不要再补前置空格,补了会变成正文里真的多一个空格
                                        .data(StreamPayload.envelope(chunk.text())));
                            } catch (IOException e) {
                                // 客户端断开时这里会抛,完成 emitter 让资源释放
                                emitter.completeWithError(e);
                            }
                        },
                        // 流异常 → 补发一个 error 事件,再正常收尾
                        error -> {
                            if (onError != null) {
                                onError.accept(error);
                            }
                            // ⚠️ 别用 completeWithError:那会把异常抛回容器,
                            //    前端在 SSE 里读到的就只剩一段被截断的流(或者一个 500 JSON 体),
                            //    压根不知道发生了什么。补一个 error 事件,前端才拿得到原因。
                            try {
                                emitter.send(SseEmitter.event().name("error")
                                        .data(StreamPayload.envelope(ChatContentSupport.errorTip(error))));
                            } catch (IOException e) {
                                // 客户端已经断开,忽略
                            }
                            emitter.complete();
                        },
                        () -> {
                            String answer = body.toString();
                            // 一条正文分片都没有 = 思考链吃光了 max_tokens(stop_reason=max_tokens),
                            // 补发一个 error 事件说明原因,前端据此提示用户,而不是显示空气泡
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
