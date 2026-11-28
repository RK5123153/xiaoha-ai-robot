package com.quanxiaoha.xiaohaairobot.advisor;

import com.quanxiaoha.xiaohaairobot.LogCapture;
import com.quanxiaoha.xiaohaairobot.support.ChatContentSupport;
import org.apache.logging.log4j.Level;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.ai.chat.client.ChatClientRequest;
import org.springframework.ai.chat.client.ChatClientResponse;
import org.springframework.ai.chat.client.advisor.api.CallAdvisor;
import org.springframework.ai.chat.client.advisor.api.CallAdvisorChain;
import org.springframework.ai.chat.client.advisor.api.StreamAdvisor;
import org.springframework.ai.chat.client.advisor.api.StreamAdvisorChain;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.model.Generation;
import org.springframework.ai.chat.prompt.Prompt;
import reactor.core.publisher.Flux;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * {@link StreamAnswerAdvisor} 的单元测试 —— 钉住「打印完整回答」这件事的三个关键行为:
 * 分片要拼起来、思考链不能混进正文、流中断要留下已收到的部分。
 *
 * <p>不起 Spring 上下文、不连模型:直接拿假的分片喂给 advisor。
 */
class StreamAnswerAdvisorTests {

    private static final String PACKAGE_LOGGER = "com.quanxiaoha.xiaohaairobot";

    @Test
    @DisplayName("流式:分片拼成一条完整回答")
    void aggregatesChunksIntoFullAnswer() {
        try (LogCapture capture = new LogCapture(PACKAGE_LOGGER)) {
            Flux<ChatClientResponse> flux = Flux.just(chunk("你好", false), chunk(",我是小哈", false));

            new StreamAnswerAdvisor().adviseStream(request(), new FakeStreamChain(flux)).blockLast();

            String info = capture.textOf(Level.INFO);
            assertTrue(info.contains("AI 完整回答开始"), "该打出完整回答的横幅:" + info);
            assertTrue(info.contains("你好,我是小哈"), "分片该按顺序拼起来:" + info);
        }
    }

    @Test
    @DisplayName("思考链不进正文(Anthropic 协议:思考链在 anthropicThinkingContents 里)")
    void keepsThinkingOutOfAnswer() {
        try (LogCapture capture = new LogCapture(PACKAGE_LOGGER)) {
            Flux<ChatClientResponse> flux = Flux.just(
                    chunk("Let me think about it...", true),
                    chunk("最终答案", false));

            new StreamAnswerAdvisor().adviseStream(request(), new FakeStreamChain(flux)).blockLast();

            String info = capture.textOf(Level.INFO);
            assertTrue(info.contains("最终答案"), "正文该在:" + info);
            assertFalse(info.contains("Let me think"), "思考链不该混进正文:" + info);
            assertTrue(capture.textOf(Level.DEBUG).contains("Let me think"),
                    "思考链该留在 DEBUG 里 —— 排查时才看");
        }
    }

    @Test
    @DisplayName("流中断:把已经收到的部分打出来")
    void logsPartialAnswerOnError() {
        try (LogCapture capture = new LogCapture(PACKAGE_LOGGER)) {
            Flux<ChatClientResponse> flux = Flux.concat(
                    Flux.just(chunk("说到一半", false)),
                    Flux.error(new IllegalStateException("上游挂了")));

            assertThrows(RuntimeException.class,
                    () -> new StreamAnswerAdvisor().adviseStream(request(), new FakeStreamChain(flux)).blockLast());

            String error = capture.textOf(Level.ERROR);
            assertTrue(error.contains("上游挂了"), "错误原因要留下:" + error);
            assertTrue(error.contains("说到一半"), "已收到的部分要留下,不然这一轮等于没日志:" + error);
        }
    }

    @Test
    @DisplayName("同步:一次调用就把完整回答打出来")
    void logsSyncAnswer() {
        try (LogCapture capture = new LogCapture(PACKAGE_LOGGER)) {
            new StreamAnswerAdvisor().adviseCall(request(), new FakeCallChain(chunk("同步回答", false)));

            String info = capture.textOf(Level.INFO);
            assertTrue(info.contains("同步回答"), info);
            assertTrue(info.contains("AI 完整回答开始"), info);
        }
    }

    @Test
    @DisplayName("order = 99 —— 排在 advisor 链最内层,贴着模型")
    void isInnermostAdvisor() {
        assertTrue(new StreamAnswerAdvisor().getOrder() > 0,
                "order 越大越靠内层(贴着模型),要拿到模型吐出来的原始分片");
    }

    // ────────────────────────── 内部方法 ──────────────────────────

    /** 造一个分片;thinking=true 时模拟 Anthropic 协议把思考文本放进正文的情况 */
    private static ChatClientResponse chunk(String text, boolean thinking) {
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
        return ChatClientResponse.builder()
                .chatResponse(new ChatResponse(List.of(new Generation(message))))
                .build();
    }

    /** 模拟 Spring AI 内部的思考链记录(生产代码靠同名方法反射取值) */
    record Thinking(String thinking) {
    }

    private static ChatClientRequest request() {
        return ChatClientRequest.builder().prompt(new Prompt("你好")).build();
    }

    /** 假的流式链:直接返回给定的流 */
    private record FakeStreamChain(Flux<ChatClientResponse> flux) implements StreamAdvisorChain {

        @Override
        public Flux<ChatClientResponse> nextStream(ChatClientRequest chatClientRequest) {
            return this.flux;
        }

        @Override
        public List<StreamAdvisor> getStreamAdvisors() {
            return List.of();
        }

        @Override
        public StreamAdvisorChain copy(StreamAdvisor after) {
            throw new UnsupportedOperationException("测试里用不到");
        }
    }

    /** 假的同步链:直接返回给定的响应 */
    private record FakeCallChain(ChatClientResponse response) implements CallAdvisorChain {

        @Override
        public ChatClientResponse nextCall(ChatClientRequest chatClientRequest) {
            return this.response;
        }

        @Override
        public List<CallAdvisor> getCallAdvisors() {
            return List.of();
        }

        @Override
        public CallAdvisorChain copy(CallAdvisor after) {
            throw new UnsupportedOperationException("测试里用不到");
        }
    }
}
