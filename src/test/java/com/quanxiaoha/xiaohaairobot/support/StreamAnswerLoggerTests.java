package com.quanxiaoha.xiaohaairobot.support;

import com.quanxiaoha.xiaohaairobot.LogCapture;
import org.apache.logging.log4j.Level;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.model.Generation;
import reactor.core.publisher.Flux;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * {@link StreamAnswerLogger} 的单元测试 —— 直连 ChatModel 的路径靠它打印完整回答。
 *
 * <p>钉的是两件容易出事的事:超长的回答不能把日志撑爆,没有正文时要说清楚原因
 * (而不是打一个空 banner 让人以为模型没理你)。
 */
class StreamAnswerLoggerTests {

    private static final String PACKAGE_LOGGER = "com.quanxiaoha.xiaohaairobot";

    @Test
    @DisplayName("超长的回答会被截断,并标明原长度")
    void clipsOverlongAnswer() {
        try (LogCapture capture = new LogCapture(PACKAGE_LOGGER)) {
            String huge = "长".repeat(StreamAnswerLogger.MAX_ANSWER_CHARS + 500);

            StreamAnswerLogger.logAnswer(Flux.just(chunk(huge, false))).blockLast();

            String info = capture.textOf(Level.INFO);
            assertTrue(info.contains("已截断"), "超长就该截断:" + info.length() + " 字");
            assertTrue(info.contains(String.valueOf(huge.length())), "要标明原长度,免得以为模型就答了这么多");
        }
    }

    @Test
    @DisplayName("一条正文都没有 → 打 WARN 说清楚原因,而不是打一个空横幅")
    void warnsWhenAnswerIsEmpty() {
        try (LogCapture capture = new LogCapture(PACKAGE_LOGGER)) {
            StreamAnswerLogger.logAnswer(Flux.just(chunk("", false))).blockLast();

            String warn = capture.textOf(Level.WARN);
            assertTrue(warn.contains("没有正文输出"), warn);
            assertFalse(capture.textOf(Level.INFO).contains("AI 完整回答开始"),
                    "没有正文就不该打完整回答的横幅");
        }
    }

    @Test
    @DisplayName("思考链单独打 DEBUG,正文打 INFO")
    void separatesThinkingFromAnswer() {
        try (LogCapture capture = new LogCapture(PACKAGE_LOGGER)) {
            StreamAnswerLogger.logAnswer(Flux.just(
                    chunk("思考中...", true),
                    chunk("正文", false))).blockLast();

            assertTrue(capture.textOf(Level.INFO).contains("正文"), "正文该在 INFO");
            assertFalse(capture.textOf(Level.INFO).contains("思考中"), "思考链不该在 INFO");
            assertTrue(capture.textOf(Level.DEBUG).contains("思考中"), "思考链该在 DEBUG");
        }
    }

    @Test
    @DisplayName("OpenAI 协议:思考文本在 reasoningContent 里,也要分流出去")
    void separatesOpenAiReasoningContent() {
        try (LogCapture capture = new LogCapture(PACKAGE_LOGGER)) {
            // OpenAI 的流式:思考链和正文是两个分片 —— 思考链那个分片没有正文
            AssistantMessage thinking = AssistantMessage.builder()
                    .content("")
                    .properties(Map.of("reasoningContent", "OpenAI 的思考链"))
                    .build();
            Flux<ChatResponse> flux = Flux.just(
                    new ChatResponse(List.of(new Generation(thinking))),
                    chunk("正文", false));

            StreamAnswerLogger.logAnswer(flux).blockLast();

            assertTrue(capture.textOf(Level.INFO).contains("正文"), "正文该在 INFO");
            assertFalse(capture.textOf(Level.INFO).contains("OpenAI 的思考链"), "思考链不该在 INFO");
            assertTrue(capture.textOf(Level.DEBUG).contains("OpenAI 的思考链"), "思考链该在 DEBUG");
        }
    }

    /** 造一个分片;thinking=true 时模拟 Anthropic 协议(思考链整条在 metadata 里,正文是空的) */
    private static ChatResponse chunk(String text, boolean thinking) {
        // ⚠️ 实测(Spring AI 2.0.1 + MiniMax):Anthropic 协议的思考分片**没有正文**,
        //    整条思考链在最后一帧的 metadata["anthropicThinkingContents"] 里 ——
        //    所以这里按真实形状造帧,别再往 content 里塞思考文本(那是以前的错误假设)。
        AssistantMessage message = thinking
                ? AssistantMessage.builder()
                        .content("")
                        .properties(Map.of(ChatContentSupport.ANTHROPIC_THINKING_CONTENTS,
                                List.of(new Thinking(text))))
                        .build()
                : AssistantMessage.builder()
                        .content(text)
                        .properties(Map.of())
                        .build();
        return new ChatResponse(List.of(new Generation(message)));
    }

    /** 模拟 Spring AI 内部的思考链记录(生产代码靠同名方法反射取值) */
    record Thinking(String thinking) {
    }
}
