package com.quanxiaoha.xiaohaairobot.support;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.ai.chat.model.ChatResponse;
import reactor.core.publisher.Flux;

import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Function;

/**
 * 流式回答的日志聚合器 —— 把「一堆分片」收敛成「一条完整回答」再打出来。
 *
 * <p>教程里的 {@code CustomStreamLoggerAdvisor} 是逐块 {@code getOutput().getText()} 往容器里拼,
 * 这里做了三处调整(都是本项目实际踩到的坑):
 *
 * <ol>
 *   <li><b>思考链和正文分开</b>:Anthropic 协议(MiniMax 走的就是它)把思考文本放在
 *       {@code output.getText()} 里,靠 {@code metadata["thinking"]} 标记 —— 直接拼 getText()
 *       会把一整段英文思考过程当成正文打印出来。这里复用 {@link StreamChunkExtractor} 分流:
 *       正文打 INFO,思考链打 DEBUG。</li>
 *   <li><b>分片打 DEBUG、完整回答打 INFO</b>:一次长回答几百个分片,逐片打 INFO 会把控制台刷爆,
 *       真正的「完整回答」反而被淹了。</li>
 *   <li><b>有上限</b>:完整回答最多打印 {@link #MAX_ANSWER_CHARS} 字,超了截断并标明原长度
 *       (模型偶尔会吐几万字,不截断的话日志文件会被单条记录撑爆)。</li>
 * </ol>
 *
 * <p>「完整回答」的日志由两处负责,别重复打:
 * <ul>
 *   <li>走 ChatClient 的路径 → {@code StreamAnswerAdvisor}(advisor 链里,能看到原始模型流);</li>
 *   <li>直连 ChatModel 的路径 → {@code SseChatSupport.stream()}(没有 advisor 链,只能在这一层打)。</li>
 * </ul>
 */
public final class StreamAnswerLogger {

    /** 完整回答最多打印多少字(超出截断) */
    public static final int MAX_ANSWER_CHARS = 20000;

    /** 思考链最多打印多少字(超出截断)—— 思考链是排查用的,不用给正文那么大的额度 */
    public static final int MAX_THINKING_CHARS = 4000;

    private static final Logger log = LoggerFactory.getLogger(StreamAnswerLogger.class);

    private StreamAnswerLogger() {
    }

    /**
     * 包装一条流:逐块 DEBUG 打印,流正常结束时 INFO 打印完整回答。
     *
     * @param flux 模型流
     * @return 包装后的流(元素类型不变)
     */
    public static Flux<ChatResponse> logAnswer(Flux<ChatResponse> flux) {
        return logAnswer(flux, Function.identity());
    }

    /**
     * 包装一条流 —— 分片本身不是 {@link ChatResponse} 时用这个重载
     * (advisor 链里的分片是 {@code ChatClientResponse},要用它的 {@code chatResponse()} 掏出来)。
     *
     * @param flux      模型流
     * @param extractor 从分片里取 ChatResponse 的函数(拿不到就返回 null,那一帧跳过)
     * @param <T>       分片类型
     * @return 包装后的流(元素类型不变)
     */
    public static <T> Flux<T> logAnswer(Flux<T> flux, Function<T, ChatResponse> extractor) {
        // ⚠️ Reactor 的信号是串行的 —— doOnNext 不会并发执行,普通 StringBuilder 就是安全的,
        //    用 AtomicReference<StringBuilder> 包一层反而是误导(它并不让 StringBuilder 变成线程安全的)。
        StringBuilder body = new StringBuilder();
        StringBuilder thinking = new StringBuilder();
        // 结束原因只有最后一个 chunk 才填得全,中间 chunk 拿到的都是 null
        AtomicReference<String> finishReason = new AtomicReference<>();
        // ⚠️ 每条流一个提取器:它记着「思考链已经拿到多少」,用来把 Spring AI 的累积值换算成增量
        //    (Spring AI 2.0.1 的流式 reasoningContent 是累积值,见 StreamChunkExtractor)。
        StreamChunkExtractor chunkExtractor = new StreamChunkExtractor();

        return flux
                .doOnNext(chunk -> {
                    ChatResponse cr = extractor.apply(chunk);
                    if (cr == null) {
                        return;
                    }
                    String reason = ChatContentSupport.extractFinishReason(cr);
                    if (reason != null) {
                        finishReason.set(reason);
                    }
                    ChatContentSupport.StreamChunk sc = chunkExtractor.extract(cr);
                    if (sc.isEmpty()) {
                        // 空帧(message_start / ping / signature)没有文本,跳过
                        return;
                    }
                    if (sc.hasReasoning()) {
                        log.debug("[StreamAnswer] chunk(thinking): {}", sc.reasoning());
                        thinking.append(sc.reasoning());
                    }
                    if (sc.hasText()) {
                        log.debug("[StreamAnswer] chunk(message): {}", sc.text());
                        body.append(sc.text());
                    }
                })
                .doOnComplete(() -> {
                    if (!thinking.isEmpty()) {
                        log.debug("[StreamAnswer] ===== 思考链开始(共 {} 字)=====\n{}\n===== 思考链结束 =====",
                                thinking.length(), clip(thinking.toString(), MAX_THINKING_CHARS));
                    }
                    logComplete(body.toString(), finishReason.get());
                })
                .doOnError(error -> {
                    // 流中断(上游挂了 / 连接断了):把已经收到的部分打出来,
                    // 不然这一轮在日志里等于什么都没留下,没法复盘。
                    log.error("[StreamAnswer] 流中断,已收到 {} 字正文,错误: {}",
                            body.length(), error.getMessage(), error);
                    if (body.length() > 0) {
                        log.error("[StreamAnswer] ===== 中断前已收到的正文开始 =====\n{}\n===== 中断前已收到的正文结束 =====",
                                clip(body.toString(), MAX_ANSWER_CHARS));
                    }
                });
    }

    /**
     * 打印一条完整回答 —— 直连 ChatModel 的同步路径用这个
     * (走 ChatClient 的同步路径由 {@code StreamAnswerAdvisor} 打,别重复打)。
     *
     * @param response 模型响应
     */
    public static void logComplete(ChatResponse response) {
        if (response == null) {
            return;
        }
        logComplete(ChatContentSupport.extractAnswer(response), ChatContentSupport.extractFinishReason(response));
    }

    /**
     * 打印一条完整回答(同步路径直接调这个)。
     *
     * <p>正文为空时打 WARN 而不是打一个空 banner —— 那说明模型压根没吐出正文
     * (多半是思考链把 max_tokens 吃光了),这个结论比「空回答」本身更有价值。
     *
     * @param answer       正文
     * @param finishReason 结束原因(可为 null)
     */
    public static void logComplete(String answer, String finishReason) {
        if (answer == null || answer.isBlank()) {
            // ⚠️ tool_use **不是错误**:开了工具时,模型的第一轮就是「发起工具调用」,
            //    工具结果回来后它还会再跑一轮 —— 这一轮没有正文是正常的。
            //    (advisor 链里 ToolCallingAdvisor 在最外层,本类在贴着模型的内层,
            //     所以每一轮模型调用都会走到这里。)
            //    打 WARN 会把真正的错误淹掉,而「请重试或换一个模型」更是错误建议。
            if ("tool_use".equalsIgnoreCase(finishReason)) {
                log.info("[StreamAnswer] 本轮只发出了工具调用,没有正文(等工具结果回来后会继续)");
                return;
            }
            // ⚠️ pause_turn 同样**不是错误**:厂商把这一轮挂起了(联网搜索之后常见),
            //    上层会原样重发一遍(见 app.chat-retry.pause-turn-attempts)。
            //    这里打 WARN 会让「重试一次就成功了」也变成一条刺眼的告警。
            //    ⚠️ 只说事实,不说「上层会重试」—— 这一层挨着模型,它不知道上层怎么处理。
            if (ChatContentSupport.isPausedTurn(finishReason)) {
                log.info("[StreamAnswer] 厂商把这一轮挂起了(finishReason=pause_turn),没有正文");
                return;
            }
            log.warn("[StreamAnswer] 本轮没有正文输出(finishReason={})→ {}",
                    finishReason, ChatContentSupport.emptyAnswerTip(finishReason));
            return;
        }
        log.info("\n[StreamAnswer] ===== AI 完整回答开始(共 {} 字,finishReason={})=====\n{}\n"
                        + "[StreamAnswer] ===== AI 完整回答结束 =====",
                answer.length(), finishReason, clip(answer, MAX_ANSWER_CHARS));
    }

    /**
     * 截断过长文本 —— 超出上限时在末尾标明原长度,免得看的人以为模型就答了这么多。
     *
     * @param text 原文
     * @param max  最大长度
     * @return 截断后的文本
     */
    private static String clip(String text, int max) {
        if (text == null || text.length() <= max) {
            return text;
        }
        return text.substring(0, max) + "\n…(已截断,完整长度 " + text.length() + " 字)";
    }
}
