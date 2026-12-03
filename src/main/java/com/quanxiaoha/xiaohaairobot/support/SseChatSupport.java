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
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BiConsumer;
import java.util.function.Consumer;
import java.util.function.Supplier;

/**
 * 把模型流统一转成 SSE 事件 —— 全部对话路径共用同一套协议。
 *
 * <p><b>事件分流约定</b>:正文 → {@code event: message}(EventSource.onmessage 自动收到);思考链 → {@code event: thinking}(需显式 addEventListener,不监听就忽略);联网搜索的来源 → {@code event: source}(同上,data 是 JSON 数组 {@code [{"title":"…","url":"…"}]});知识库命中的那几条 → {@code event: knowledge}(同上,数组);自动重试 → {@code event: retry}(同上,前端不监听就忽略);错误 → {@code event: error}。data 是 JSON 信封 {@code {"v":"分片原文"}}(见 {@link StreamPayload})。
 *
 * <p>⚠️ <b>协议只认这一处,加事件得前后端一起改</b>(前端在 {@code utils/stream-events.js}):后端多发一种,前端不认就收不到。
 *
 * <p>⚠️ <b>thinking 带的是增量,不是全量</b>:Spring AI 2.0.1 的流式 {@code reasoningContent}
 * 是累积值(每帧带「到目前为止的完整推理」),后端换算成增量再下发 ——
 * 前端直接往尾巴上追加就行,不用自己做去重(见 {@link StreamChunkExtractor})。
 * 同一帧里正文和思考链可能同时出现,这时会连发两个事件(先 thinking,后 message)。
 *
 * <p>⚠️ <b>失败也走 SSE 协议</b>:模型报错、上游挂了、连接断了 —— 一律补发一个 {@code event: error}
 * 再正常收尾,而不是把异常抛回容器。抛回去的话,前端要么收到一个 500 的 JSON 体
 * (在 SSE 的解析器里读不到),要么只看到一段被截断的流 —— 两种都看不出「到底哪错了」。
 *
 * <p>⚠️ <b>厂商把这一轮挂起时自动重试</b>:见 {@link #pump(Supplier, int, SseEmitter, TurnHandler)}。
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
     * @param chatModel   本次用的模型(直连 ChatModel 的路径)
     * @param prompt      本次要发出去的提示词(角色和正文都在里面)
     * @param timeoutMs   SSE 超时(毫秒)
     * @param maxAttempts 这一轮最多试几次(厂商挂起时自动重试,见 {@link #pump})
     * @param onAnswer    流正常结束且有正文时的回调(参数是完整正文)
     * @param onEmpty     流正常结束但没有正文时的回调(参数是结束原因 + 这一轮试了几次)
     */
    public static SseEmitter stream(ChatModel chatModel, Prompt prompt, long timeoutMs, int maxAttempts,
                                    Consumer<String> onAnswer, BiConsumer<String, Integer> onEmpty) {
        SseEmitter emitter = new SseEmitter(timeoutMs);
        // ⚠️ 每次尝试都重新订阅一次模型流 —— 重试要的是「原样再发一遍」,
        //    不是把上一次的分片再放一遍。
        pump(() -> StreamAnswerLogger.logAnswer(chatModel.stream(prompt)), maxAttempts, emitter,
                (answer, reasoning) -> onAnswer.accept(answer), onEmpty, null);
        return emitter;
    }

    /**
     * 订阅模型流并把分片推给浏览器。
     *
     * <p>⚠️ 这个重载<b>不关心思考链</b>(回调只拿到正文)—— 给「不落库」的路径用
     * (比如客服问答:它只打条日志)。要落库的路径用 {@link #pump(Supplier, int, SseEmitter, TurnHandler)},
     * 那边能拿到完整的思考链。
     *
     * @param attempts    「一次尝试」的取法 —— 每次调用都重新订阅一条新的模型流
     * @param maxAttempts 这一轮最多试几次(含第一次);1 = 不重试
     * @param emitter     要往哪个 SSE 连接推分片
     * @param onAnswer    流正常结束<b>且有正文</b>时的回调,参数是拼好的完整正文(思考链不会进来)
     * @param onEmpty     流正常结束但<b>一条正文都没有</b>时的回调,参数是(结束原因, 试了几次)
     */
    public static void pump(Supplier<Flux<ChatResponse>> attempts,
                            int maxAttempts,
                            SseEmitter emitter,
                            Consumer<String> onAnswer,
                            BiConsumer<String, Integer> onEmpty) {
        pump(attempts, maxAttempts, emitter, (answer, reasoning) -> onAnswer.accept(answer), onEmpty, null);
    }

    /**
     * 订阅模型流并把分片推给浏览器 —— 收尾动作交给一个具名的 {@link TurnHandler}。
     *
     * <p>这是<b>推荐</b>的用法:三种结局(完成 / 没正文 / 出错)各有固定含义,
     * 收尾动作(写记忆 / 归档)只有一处实现(见 {@code ChatSupport#turnHandler}),
     * 各条对话路径不用各写一份。
     *
     * @param attempts    「一次尝试」的取法 —— 每次调用都重新订阅一条新的模型流
     * @param maxAttempts 这一轮最多试几次(含第一次);1 = 不重试
     * @param emitter     要往哪个 SSE 连接推分片
     * @param handler     这一轮的收尾动作
     */
    public static void pump(Supplier<Flux<ChatResponse>> attempts,
                            int maxAttempts,
                            SseEmitter emitter,
                            TurnHandler handler) {
        pump(attempts, maxAttempts, emitter, handler::onAnswer,
                (reason, tries) -> handler.onEmpty(reason, tries), handler::onError);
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
     * <p>⚠️ <b>厂商挂起这一轮时自动重试</b>({@code finishReason=pause_turn}):
     * 联网搜索之后、模型正在组织答案时被打断,这一轮就以「没有正文」收场 ——
     * 用户看到的是一条警告 + 一个空空气泡,得自己再问一遍。
     * Anthropic 协议里 {@code pause_turn} 的标准处理就是「把同一个请求再发一次」,
     * 所以这里自动重试({@code app.chat-retry.pause-turn-attempts} 控制最多试几次),
     * 用户不用管。重试前会先给前端补一个 {@code event: retry}。
     *
     * <p>⚠️ <b>只在「一个字都没吐」时才重试</b>:已经吐了一半正文再被挂起,
     * 重发会把那半截重复一遍 —— 那比少答几句更糟。这种情况直接把已有的半截当答案。
     *
     * @param attempts    「一次尝试」的取法 —— <b>每次调用都重新订阅一条新的模型流</b>,
     *                    所以重试能真的重新发一遍请求(而不是把上一遍的分片再放一遍)
     * @param maxAttempts 这一轮最多试几次(含第一次);1 = 不重试
     * @param emitter     要往哪个 SSE 连接推分片
     * @param onAnswer    流正常结束且有正文时的回调(参数:完整正文 + 完整思考链)
     * @param onEmpty     流正常结束但没有正文时的回调(参数:结束原因 + 这一轮试了几次)
     * @param onError     流异常时的回调(可为 null)
     */
    public static void pump(Supplier<Flux<ChatResponse>> attempts,
                            int maxAttempts,
                            SseEmitter emitter,
                            BiConsumer<String, String> onAnswer,
                            BiConsumer<String, Integer> onEmpty,
                            Consumer<Throwable> onError) {
        // ⚠️ 客户端断开 / 整条流超时之后,不要再发起下一次尝试 ——
        //    人都走了,再花一次联网搜索的钱没有意义。
        AtomicBoolean stopped = new AtomicBoolean();

        // ⚠️ **emitter 超时(整条流超过 app.sse.timeout-ms)时补发一个 error 事件**。
        //    不补的话,前端看到的是「流正常结束但一个字都没有」——
        //    只会显示「抱歉,模型这次没返回内容」,用户完全不知道是超时了。
        //    (模型自己超时是另一条路:那是 flux 报错,本来就带 error 事件。)
        emitter.onTimeout(() -> {
            stopped.set(true);
            Long timeoutMs = emitter.getTimeout();
            log.warn("[sse] 整条流超时({} ms),已结束", timeoutMs);
            try {
                emitter.send(SseEmitter.event().name("error")
                        .data(StreamPayload.envelope(timeoutMs == null
                                ? "模型响应超时,请重试"
                                : "模型响应超时(超过 " + (timeoutMs / 1000) + " 秒还没答完),请重试")));
            } catch (IOException | IllegalStateException ignored) {
                // 客户端已经走了 —— 补发失败无所谓,反正没人收
            }
            // ⚠️ 收尾用 complete() 而不是 completeWithError():
            //    超时是「这条流到此为止」的正常结局,不是服务端故障。
            emitter.complete();
        });

        subscribeAttempt(attempts, maxAttempts, emitter, onAnswer, onEmpty, onError, stopped, 1);
    }

    /**
     * 跑一次尝试;这一轮被厂商挂起而且一个字都没吐时,自动再试一次。
     *
     * <p>⚠️ <b>每次尝试的状态都是全新的</b>(正文累加器 / 思考链提取器 / 结束原因 / 来源):
     * 上一遍攒的东西不能带进这一遍 —— 上一遍的正文是空的(不然也不会重试),
     * 思考链提取器更是必须重置(它记着「上次拿到多少」,带进下一遍会把新内容当成旧内容丢掉)。
     *
     * @param attempts    「一次尝试」的取法
     * @param maxAttempts 这一轮最多试几次(含第一次);1 = 不重试
     * @param emitter     要往哪个 SSE 连接推分片
     * @param onAnswer    流正常结束且有正文时的回调(参数:完整正文 + 完整思考链)
     * @param onEmpty     流正常结束但没有正文时的回调(参数:结束原因 + 这一轮试了几次)
     * @param onError     流异常时的回调(可为 null)
     * @param stopped     「已经收尾了」的标记(客户端断开 / 超时)—— 为 true 时不再重试
     * @param attempt     这是第几次尝试(从 1 开始)
     */
    private static void subscribeAttempt(Supplier<Flux<ChatResponse>> attempts,
                                         int maxAttempts,
                                         SseEmitter emitter,
                                         BiConsumer<String, String> onAnswer,
                                         BiConsumer<String, Integer> onEmpty,
                                         Consumer<Throwable> onError,
                                         AtomicBoolean stopped,
                                         int attempt) {
        // 只累积正文,用来判断「模型是不是压根没吐正文」
        StringBuilder body = new StringBuilder();
        // ⚠️ 每条流一个提取器:它把 Spring AI 的「累积值」思考链换算成增量,并攒出思考链全文
        //    (Spring AI 2.0.1 的流式 reasoningContent 是累积值,见 StreamChunkExtractor)。
        StreamChunkExtractor chunkExtractor = new StreamChunkExtractor();
        // 记下模型的结束原因(max_tokens 截断时能定位问题)
        AtomicReference<String> finishReason = new AtomicReference<>();
        AtomicReference<List<ChatSource>> sources = new AtomicReference<>(List.of());

        attempts.get()
                .doOnNext(cr -> {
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
                                // ⚠️ **客户端断开不是服务端故障** —— 浏览器切走 / 关标签页 /
                                //    系统休眠 / 换网络,都会让写操作抛 IOException。
                                // ⚠️ **别用 completeWithError(e)**:那会让 Spring 把这个
                                //    IOException 当成「请求出错」走异步错误分支,
                                //    日志里就是一条 ERROR + 一整坨 Tomcat 的写栈 ——
                                //    正是教程《联网搜索 Bug 修复:连接断开问题》里贴的那一段。
                                //    complete() 才是「这条流到此为止」的正常语义。
                                stopped.set(true);
                                log.info("[sse] 客户端已断开,停止推送(已送出 {} 字)", body.length());
                                emitter.complete();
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
                            String reason = finishReason.get();

                            // ⚠️ **厂商把这一轮挂起了**(pause_turn)而且一个字都没吐 →
                            //    原样重发一次(Anthropic 协议里 pause_turn 的标准处理)。
                            //    典型场景:联网搜索的结果已经拿到、模型正在组织答案时被打断。
                            //    不重试的话,用户看到的就是一条警告 + 一个空空气泡,得自己再问一遍。
                            if (!stopped.get()
                                    && attempt < maxAttempts
                                    && ChatContentSupport.shouldRetry(reason, body.toString().isBlank())) {
                                log.warn("[sse] 这一轮没有正文(finishReason={}),第 {} 次尝试"
                                        + " → 自动重试(第 {} 次尝试)", reason, attempt, attempt + 1);
                                // ⚠️ 这一遍的思考链**不**进归档:它已经被厂商挂起了(是条死路),
                                //    前端收到 event: retry 时会把这段思考链清掉。
                                //    归档只留**最后一次**尝试的思考链 —— 和用户当时屏幕上看到的对得上
                                //    (刷新页面回看的思考过程 = 屏幕上的那份)。
                                sendRetryNotice(emitter, attempt + 1);
                                subscribeAttempt(attempts, maxAttempts, emitter, onAnswer, onEmpty, onError,
                                        stopped, attempt + 1);
                                return;
                            }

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
                                String tip = ChatContentSupport.emptyAnswerTip(reason, attempt);
                                try {
                                    emitter.send(SseEmitter.event().name("error")
                                            .data(StreamPayload.envelope(tip)));
                                } catch (IOException | IllegalStateException e) {
                                    // 客户端已经断开,忽略
                                }
                                // 先收尾再归档(见下面的注释)
                                emitter.complete();
                                if (onEmpty != null) {
                                    onEmpty.accept(reason, attempt);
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
                        });
    }

    /**
     * 「正在重试」的通知 → {@code event: retry}。
     *
     * <p>⚠️ 前端不监听就忽略(和 {@code event: thinking} / {@code event: source} 一样),
     * 监听了就用它把上一遍的思考链清掉、提示用户「正在重试」。
     *
     * <p>⚠️ <b>文案由后端出</b>:前端只负责显示,不在自己这边另写一套说法 ——
     * 两边各写一套的话,改了一边另一边就对不上了(用户看到的提示和日志里说的不是一回事)。
     */
    private static void sendRetryNotice(SseEmitter emitter, int nextAttempt) {
        try {
            emitter.send(SseEmitter.event().name("retry")
                    .data(StreamPayload.envelope("上一轮被厂商中断了，正在重试（第 " + nextAttempt + " 次尝试）…")));
        } catch (IOException | IllegalStateException e) {
            // 客户端已经断开 —— 重试也没意义了(下一轮的 send 会自己发现 emitter 收尾了)
        }
    }
}
