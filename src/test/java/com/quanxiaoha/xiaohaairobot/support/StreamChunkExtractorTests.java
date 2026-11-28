package com.quanxiaoha.xiaohaairobot.support;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.model.Generation;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * {@link StreamChunkExtractor} 的单元测试 —— 钉住「累积值 → 增量」这层换算。
 *
 * <p>为什么这层换算必须钉死:Spring AI 2.0.1 的流式 {@code reasoningContent} 是<b>累积值</b>
 * (每帧带「到目前为止的完整推理」)。不做换算的话,前端会收到 N 份重复的思考链,
 * 而且<b>看起来像模型在反复重说同一段话</b> —— 这种问题极难排查。
 */
class StreamChunkExtractorTests {

    @Test
    @DisplayName("累积值 → 增量:每帧只给新增的那一段")
    void convertsAccumulatedReasoningToDelta() {
        StreamChunkExtractor extractor = new StreamChunkExtractor();

        assertEquals("我在想", extractor.extract(reasoningChunk("我在想")).reasoning());
        assertEquals("该答什么", extractor.extract(reasoningChunk("我在想该答什么")).reasoning());
        assertEquals("呢", extractor.extract(reasoningChunk("我在想该答什么呢")).reasoning());
    }

    @Test
    @DisplayName("累积值没变 → 这一帧没有新的思考内容")
    void emitsNothingWhenReasoningUnchanged() {
        StreamChunkExtractor extractor = new StreamChunkExtractor();

        extractor.extract(reasoningChunk("我在想"));
        assertEquals("", extractor.extract(reasoningChunk("我在想")).reasoning(),
                "累积值和上一帧一样 → 没有新增");
    }

    @Test
    @DisplayName("同一个分片里既有正文又有思考链 → 两个都要,不能丢掉任何一个")
    void keepsBothContentAndReasoning() {
        StreamChunkExtractor extractor = new StreamChunkExtractor();

        ChatContentSupport.StreamChunk chunk = extractor.extract(chunkWith("这是正文", "这是思考链"));

        assertEquals("这是正文", chunk.text(), "正文不能丢");
        assertEquals("这是思考链", chunk.reasoning(), "思考链也不能丢");
    }

    @Test
    @DisplayName("工具调用的第二轮:累积值从头开始(比上一轮短)→ 整段都算新增,不能被当成「没长」丢掉")
    void handlesAccumulationResetBetweenRounds() {
        StreamChunkExtractor extractor = new StreamChunkExtractor();

        // 第一轮:思考链长到 7 个字
        assertEquals("第一轮推理", extractor.extract(reasoningChunk("第一轮推理")).reasoning());
        // 第二轮(工具调用触发的新一次模型调用):累积器是新的,值从头开始,而且比上一轮短
        assertEquals("第二轮", extractor.extract(reasoningChunk("第二轮")).reasoning(),
                "新一轮的思考链整段都要,不能因为比上一轮短就丢掉");
        // 第二轮继续长大
        assertEquals("推理", extractor.extract(reasoningChunk("第二轮推理")).reasoning());
    }

    @Test
    @DisplayName("Anthropic:思考过程中的中间帧只有标记、没有文本 → 这一帧没有可下发的内容")
    void ignoresAnthropicThinkingMarkerWithoutText() {
        StreamChunkExtractor extractor = new StreamChunkExtractor();

        // ⚠️ 实测(Spring AI 2.0.1 + MiniMax):思考分片的 getText() 是 null,
        //    只有 metadata["thinking"]=true —— 文本整条链都在最后一帧才给。
        ChatContentSupport.StreamChunk chunk = extractor.extract(
                new ChatResponse(List.of(new Generation(AssistantMessage.builder()
                        .content("")
                        .properties(Map.of("thinking", true))
                        .build()))));

        assertEquals("", chunk.reasoning(), "这一帧没有思考文本,不能凭空造出内容");
        assertEquals("", chunk.text());
        assertTrue(chunk.isEmpty());
    }

    @Test
    @DisplayName("Anthropic:最后一帧带着整条思考链 → 整段挖出来(思考链不能整段丢掉)")
    void extractsAnthropicThinkingFromFinalChunk() {
        StreamChunkExtractor extractor = new StreamChunkExtractor();

        ChatContentSupport.StreamChunk chunk = extractor.extract(anthropicThinkingChunk(
                new Thinking("我在想怎么回答"),
                new Thinking("先拆解问题")));

        assertEquals("我在想怎么回答先拆解问题", chunk.reasoning());
        assertEquals("", chunk.text(), "思考链不能混进正文");
        assertEquals("我在想怎么回答先拆解问题", extractor.fullReasoning(), "落库要的是整条思考链");
    }

    @Test
    @DisplayName("Anthropic 的思考链和正文分片都来 → 两个都要,不能丢掉任何一个")
    void keepsAnthropicTextAndThinking() {
        StreamChunkExtractor extractor = new StreamChunkExtractor();

        extractor.extract(anthropicThinkingChunk(new Thinking("先想一下")));
        ChatContentSupport.StreamChunk chunk = extractor.extract(
                new ChatResponse(List.of(new Generation(AssistantMessage.builder()
                        .content("这是正文")
                        .build()))));

        assertEquals("这是正文", chunk.text(), "正文不能丢");
        assertEquals("先想一下", extractor.fullReasoning(), "思考链也不能丢");
    }

    @Test
    @DisplayName("空分片(message_start / ping) → 什么都没有,调用方据此跳过")
    void skipsEmptyChunk() {
        StreamChunkExtractor extractor = new StreamChunkExtractor();

        ChatContentSupport.StreamChunk chunk = extractor.extract(
                new ChatResponse(List.of(new Generation(AssistantMessage.builder().content("").build()))));

        assertTrue(chunk.isEmpty(), "空帧该被跳过");
        assertFalse(chunk.hasText());
        assertFalse(chunk.hasReasoning());
    }

    @Test
    @DisplayName("攒出来的思考链全文 = 各帧增量拼起来(落库用)")
    void accumulatesFullReasoning() {
        StreamChunkExtractor extractor = new StreamChunkExtractor();

        extractor.extract(reasoningChunk("我在想"));
        extractor.extract(reasoningChunk("我在想该答什么"));

        assertEquals("我在想该答什么", extractor.fullReasoning());
    }

    /** 造一个「只有思考链累积值」的 OpenAI 协议分片 */
    private static ChatResponse reasoningChunk(String accumulated) {
        return chunkWith("", accumulated);
    }

    /** 造一个 OpenAI 协议的分片(正文 + reasoningContent 累积值) */
    private static ChatResponse chunkWith(String text, String accumulated) {
        return new ChatResponse(List.of(new Generation(AssistantMessage.builder()
                .content(text)
                .properties(Map.of("reasoningContent", accumulated))
                .build())));
    }

    /**
     * 造一个 Anthropic 协议「最后一帧」—— 整条思考链都在 metadata["anthropicThinkingContents"] 里。
     *
     * <p>⚠️ 用测试自己的 {@link Thinking} 记录来代替 Spring AI 内部那个
     * {@code AnthropicChatModel.AnthropicThinkingContent}:那个类是<b>包级私有</b>的,
     * 外面拿不到它的类型 —— 生产代码正是靠「有个叫 thinking() 的取值方法」反射取值的,
     * 所以这里只要有个同名方法就够。
     */
    private static ChatResponse anthropicThinkingChunk(Thinking... contents) {
        return new ChatResponse(List.of(new Generation(AssistantMessage.builder()
                .content("")
                .properties(Map.of(ChatContentSupport.ANTHROPIC_THINKING_CONTENTS, List.of(contents)))
                .build())));
    }

    /** 模拟 Spring AI 内部的思考链记录(只有 thinking() 一个取值方法) */
    record Thinking(String thinking) {
    }
}
