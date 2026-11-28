package com.quanxiaoha.xiaohaairobot.support;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.prompt.Prompt;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;
import reactor.core.publisher.Flux;

import java.io.IOException;
import java.util.List;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BiConsumer;
import java.util.function.Consumer;

/**
 * 把模型流统一转成 SSE 事件 —— 全部对话路径共用同一套协议。
 *
 * <p><b>事件分流约定</b>:正文 → {@code event: message}(EventSource.onmessage 自动收到);思考链 → {@code event: thinking}(需显式 addEventListener,不监听就忽略);联网搜索的来源 → {@code event: source}(同上,data 是 JSON 数组 {@code [{"title":"…","url":"…"}]});错误 → {@code event: error}。data 是 JSON 信封 {@code {"v":"分片原文"}}(见 {@link StreamPayload})。
 *
 * <p>⚠️ <b>thinking 带的是增量,不是全量</b>:Spring AI 2.0.1 的流式 {@code reasoningContent}
 * 是累积值(每帧带「到目前为止的完整推理」),后端换算成增量再下发 ——
 * 前端直接往尾巴上追加就行,不用自己做去重(见 {@link StreamChunkExtractor})。
 * 同一帧里正文和思考链可能同时出现,这时会连发两个事件(先 thinking,后 message)。
 *
 * <p>⚠️ <b>失败也走 SSE 协议</b>:模型报错、上游挂了、连接断了 —— 一律补发一个 {@code event: error}
 * 再正常收尾,而不是把异常抛回容器。抛回去的话,前端要么收到一个 500 的 JSON 体
 * (在 SSE 的解析器里读不到),要么只看到一段被截断的流 —— 两种都看不出「到底哪错了」。
 */
public final class SseChatSupport {

    private static final Logger log = LoggerFactory.getLogger(SseChatSupport.class);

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
     * <p>⚠️ 这个重载<b>不关心思考链</b>(回调只拿到正文)—— 给「不落库」的路径用
     * (比如客服问答:它只打条日志)。要落库的路径用 {@link #pump(Flux, SseEmitter, TurnHandler)},
     * 那边能拿到完整的思考链。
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
        pump(flux, emitter, (answer, reasoning) -> onAnswer.accept(answer), onEmpty, null);
    }

    /**
     * 订阅模型流并把分片推给浏览器 —— 收尾动作交给一个具名的 {@link TurnHandler}。
     *
     * <p>这是<b>推荐</b>的用法:三种结局(完成 / 没正文 / 出错)各有固定含义,
     * 收尾动作(写记忆 / 归档)只有一处实现(见 {@code ChatSupport#turnHandler}),
     * 各条对话路径不用各写一份。
     *
     * @param flux     模型流
     * @param emitter  要往哪个 emitter 上推
     * @param handler  这一轮的收尾动作
     */
    public static void pump(Flux<ChatResponse> flux, SseEmitter emitter, TurnHandler handler) {
        pump(flux, emitter, handler::onAnswer, handler::onEmpty, handler::onError);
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
     * <p><b>回调在流收尾之后才被调用</b>:{@code emitter.complete()} 先执行,
     * 三个回调(写记忆 / 写归档)都在它之后跑。回调里是要落库的(阻塞操作),
     * 放在 complete 之前的话前端就得等数据库写完才知道「这轮结束了」。
     *
     * @param flux      模型流
     * @param emitter   要往哪个 emitter 上推
     * @param onAnswer  流正常结束且有正文时的回调(参数:完整正文 + 完整思考链)
     * @param onEmpty   流正常结束但没有正文时的回调
     * @param onError   流异常时的回调(可为 null)
     */
    public static void pump(Flux<ChatResponse> flux,
                            SseEmitter emitter,
                            BiConsumer<String, String> onAnswer,
                            Consumer<String> onEmpty,
                            Consumer<Throwable> onError) {
        // 只累积正文,用来判断「模型是不是压根没吐正文」
        StringBuilder body = new StringBuilder();
        // ⚠️ 每条流一个提取器:它把 Spring AI 的「累积值」思考链换算成增量,并攒出思考链全文
        //    (Spring AI 2.0.1 的流式 reasoningContent 是累积值,见 StreamChunkExtractor)。
        StreamChunkExtractor chunkExtractor = new StreamChunkExtractor();
        // 记下模型的结束原因(max_tokens 截断时能定位问题)
        AtomicReference<String> finishReason = new AtomicReference<>();
        // 联网搜索的来源(标题 + 链接)
        AtomicReference<List<ChatSource>> sources = new AtomicReference<>(List.of());

        flux.doOnNext(cr -> {
                    String fr = ChatContentSupport.extractFinishReason(cr);
                    if (fr != null) {
                        finishReason.set(fr);
                    }
                    // ⚠️ 来源挂在「响应级」的 metadata 上,而且往往挂在一个「没有正文」的 chunk 上 ——
                    //    那个 chunk 会被下面的 mapNotNull 丢掉,所以要在这里先捞出来。
                    List<ChatSource> found = WebSearchSupport.sourcesOf(cr);
                    if (!found.isEmpty()) {
                        sources.set(found);
                    }
                })
                .map(chunkExtractor::extract)
                .filter(chunk -> !chunk.isEmpty())
                .subscribe(
                        chunk -> {
                            try {
                                // ⚠️ 一帧里可能有正文、也可能有思考链,两个都要发 ——
                                //    OpenAI 协议下(2.0.1)思考链是累积值,同一帧里两者经常同时出现。
                                //    思考链 → event: thinking(需前端显式监听,否则自动忽略)
                                if (chunk.hasReasoning()) {
                                    emitter.send(SseEmitter.event()
                                            .name("thinking")
                                            .data(StreamPayload.envelope(chunk.reasoning())));
                                }
                                // 正文 → event: message(EventSource.onmessage 自动收到)
                                if (chunk.hasText()) {
                                    body.append(chunk.text());
                                    emitter.send(SseEmitter.event()
                                            .name("message")
                                            // ⚠️ 包成 JSON 信封后不要再补前置空格,补了会变成正文里真的多一个空格
                                            .data(StreamPayload.envelope(chunk.text())));
                                }
                            } catch (IOException e) {
                                // 客户端断开时这里会抛,完成 emitter 让资源释放
                                emitter.completeWithError(e);
                            } catch (IllegalStateException e) {
                                // ⚠️ emitter 已经收尾(上一次断连时 completeWithError 过)→ 忽略这一片。
                                //    别让它冒到 reactor 那儿:那会把这一轮记成「出错」,
                                //    可模型其实好好答完了 —— 归档里的状态就不准了。
                                log.debug("[sse] emitter 已收尾,忽略后续分片: {}", e.getMessage());
                            }
                        },
                        // 流异常 → 补发一个 error 事件,再正常收尾
                        error -> {
                            // ⚠️ 别用 completeWithError:那会把异常抛回容器,
                            //    前端在 SSE 里读到的就只剩一段被截断的流(或者一个 500 JSON 体),
                            //    压根不知道发生了什么。补一个 error 事件,前端才拿得到原因。
                            try {
                                emitter.send(SseEmitter.event().name("error")
                                        .data(StreamPayload.envelope(ChatContentSupport.errorTip(error))));
                            } catch (IOException | IllegalStateException e) {
                                // 客户端已经断开(IOException),或者 emitter 已经收尾(IllegalStateException)—— 忽略
                            }
                            // ⚠️ 先把流收尾,再做归档:归档要写 Cassandra + PostgreSQL,是阻塞的,
                            //    前端不该等着数据库写完才知道「这轮结束了」。
                            emitter.complete();
                            if (onError != null) {
                                onError.accept(error);
                            }
                        },
                        () -> {
                            String answer = body.toString();

                            // 联网搜索的来源 → event: source(前端不监听就忽略,和 event: thinking 一样)
                            List<ChatSource> found = sources.get();
                            if (!found.isEmpty()) {
                                try {
                                    emitter.send(SseEmitter.event().name("source")
                                            .data(StreamPayload.sources(found)));
                                } catch (IOException | IllegalStateException e) {
                                    // 客户端已经断开,忽略
                                }
                                log.info("[sse] 联网搜索返回 {} 条来源", found.size());
                            }

                            // 一条正文分片都没有 = 思考链吃光了 max_tokens(stop_reason=max_tokens),
                            // 补发一个 error 事件说明原因,前端据此提示用户,而不是显示空气泡
                            if (answer.isBlank()) {
                                String reason = finishReason.get();
                                String tip = ChatContentSupport.emptyAnswerTip(reason);
                                try {
                                    emitter.send(SseEmitter.event().name("error")
                                            .data(StreamPayload.envelope(tip)));
                                } catch (IOException | IllegalStateException e) {
                                    // 客户端已经断开,忽略
                                }
                                // 先收尾再归档(见下面的注释)
                                emitter.complete();
                                if (onEmpty != null) {
                                    onEmpty.accept(reason);
                                }
                                return;
                            }
                            // ⚠️ 顺序很关键:先 complete 再归档。
                            //    归档(写 Cassandra 记忆 + PostgreSQL 归档)是阻塞的数据库操作,
                            //    放在 complete 之前的话,浏览器要等两次写库完成才知道流结束了 ——
                            //    数据库慢 = 这一轮就白等;数据库卡住 = SSE 连接一直吊着(直到 5 分钟超时)。
                            emitter.complete();
                            if (onAnswer != null) {
                                // 思考链一起交给回调 —— 落库时要存(前端刷新页面还能看到当时的思考过程)
                                onAnswer.accept(answer, chunkExtractor.fullReasoning());
                            }
                        }
                );
    }
}
