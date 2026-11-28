package com.quanxiaoha.xiaohaairobot.support;

import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.model.ChatResponse;

import java.util.Map;

/**
 * 流式分片提取器 —— 把「一帧模型响应」拆成「正文增量」和「思考链增量」。
 *
 * <p><b>为什么需要它(而不是一个静态方法)</b>:Spring AI 2.0.1 起,OpenAI 兼容协议
 * (DeepSeek / 百炼 等)的流式 {@code metadata["reasoningContent"]} 是<b>累积值</b> ——
 * 每一帧带的是「从流开始到这一帧为止的完整推理内容」,不是这一帧新产生的那一段。
 * 所以消费方必须记住「上次已经拿到多少」,才能把累积值换算成增量。
 * 这个「上次拿到多少」是<b>每条流各自一份</b>的状态,所以提取器是<b>有状态</b>的,
 * 每条流 new 一个。
 *
 * <pre>
 * 帧1: reasoningContent = "我在想"          → 增量 "我在想"
 * 帧2: reasoningContent = "我在想该答什么"   → 增量 "该答什么"   ← 不是整段!
 * </pre>
 *
 * <p>⚠️ <b>不做这层换算会怎样</b>:前端会收到 N 份「我在想该答什么」(第 N 帧带的是全文),
 * 看起来像模型在反复重说同一段话;日志里的思考链长度也会按 N² 膨胀。
 *
 * <p><b>累积值是怎么来的</b>:Spring AI 把厂商各帧发来的 {@code reasoning_content}
 * <b>片段</b>串接起来(见 {@code OpenAiChatModel#internalStream} 的
 * {@code reasoningMap.merge(..., String::concat)})。所以只要厂商发的是<b>增量片段</b>
 * (DeepSeek / 百炼 / vLLM 等都是这样),串起来正好就是「到目前为止的完整推理」。
 *
 * <p>⚠️ <b>前提是厂商发增量</b>:要是哪家厂商每帧发的是<b>累积文本</b>,串接后就是
 * 「累积文本 + 累积文本」的重影,这一层救不回来(信息在 Spring AI 那层就已经丢了)。
 * 遇到这种厂商的表现是思考链里出现重复片段 —— 那要去查厂商,不是改这里。
 *
 * <p><b>两种协议的思考链位置不同</b>(实测 2026-11-28,Spring AI 2.0.1 + MiniMax):
 * <ul>
 *   <li><b>Anthropic</b>(MiniMax 走这条):思考链<b>不在 {@code getText()} 里</b> ——
 *       流式过程中每个思考分片的 {@code getText()} 都是 null(只有 {@code metadata["thinking"]=true}
 *       这个标记),整条思考链是在<b>最后一帧</b>才以 {@code metadata["anthropicThinkingContents"]}
 *       交出来的。所以这条路的思考链是<b>整段</b>的,拿不到增量;</li>
 *   <li><b>OpenAI</b>(DeepSeek / 百炼 等):思考文本在 {@code metadata["reasoningContent"]},
 *       是<b>累积值</b>,要换算成增量。</li>
 * </ul>
 *
 * <p>⚠️ 也就是说:<b>只有 OpenAI 协议能边想边给用户看</b>;
 *    Anthropic 协议要等模型答完,思考链才整段出现(前端照样能显示,只是晚一点)。
 */
public final class StreamChunkExtractor {

    /**
     * 上一帧见到的累积值原文。
     *
     * <p>⚠️ 存<b>原文</b>而不是「长度」:长度没法区分「这一轮更长的同一段推理」和
     * 「换了一轮全新的推理」(见 {@link #reasoningDelta} 的说明)。
     */
    private String lastAccumulated = "";

    /** 已经下发给前端的思考链全文(所有增量拼起来)—— 用于落库 */
    private final StringBuilder fullReasoning = new StringBuilder();

    /**
     * 从一帧模型响应里抽出正文增量和思考链增量。
     *
     * @param cr 模型响应(这一帧)
     * @return 分片;<b>不会返回 null</b> —— 空帧返回一个「什么都没有」的分片,由调用方判断要不要跳过
     */
    public ChatContentSupport.StreamChunk extract(ChatResponse cr) {
        if (cr == null || cr.getResult() == null || cr.getResult().getOutput() == null) {
            return new ChatContentSupport.StreamChunk("", "");
        }
        AssistantMessage output = cr.getResult().getOutput();
        // ⚠️ metadata 可能为 null(某些 provider 的空帧不带 metadata),不判空直接 .get() 会 NPE。
        Map<String, Object> metadata = output.getMetadata();
        if (metadata == null) {
            metadata = Map.of();
        }

        String text = output.getText();
        String reasoning = "";

        // —— 情况 1:Anthropic 协议(MiniMax 走这条)——
        //    ⚠️ 思考链**不在 getText() 里**:实测(2026-11-28,Spring AI 2.0.1 + MiniMax)
        //    流式过程中每个思考分片的 getText() 都是 null,只有 metadata["thinking"]=true;
        //    整条思考链是在**最后一帧**才以 metadata["anthropicThinkingContents"] 交出来的。
        //    所以这条路的思考链是「整段」,不是增量 —— 之前按「思考文本在 content 里」去读
        //    getText(),读到的永远是空串,思考链就这么整段丢了(前端一个 thinking 事件都收不到)。
        String anthropicThinking = ChatContentSupport.extractAnthropicThinking(metadata);
        if (anthropicThinking != null) {
            reasoning = anthropicThinking;
            text = "";
        } else if (isThinking(metadata)) {
            // 思考过程中的中间帧:只有标记、没有文本 —— 没有可下发的内容
            text = "";
        }
        // —— 情况 2:OpenAI 协议(DeepSeek / 百炼 等),思考文本单独放在 metadata["reasoningContent"] 里(累积值)——
        else {
            Object reasoningObj = metadata.get(ChatContentSupport.REASONING_CONTENT);
            if (reasoningObj != null) {
                reasoning = reasoningDelta(String.valueOf(reasoningObj));
            }
        }

        if (text == null) {
            text = "";
        }
        if (!reasoning.isEmpty()) {
            fullReasoning.append(reasoning);
        }
        return new ChatContentSupport.StreamChunk(text, reasoning);
    }

    /**
     * 这次流里已经下发的思考链全文。
     *
     * <p>用于落库(前端刷新页面后还能看到当时思考过程)。
     *
     * @return 思考链全文;没有则空串
     */
    public String fullReasoning() {
        return fullReasoning.toString();
    }

    /**
     * 把「累积值」换算成「这一帧新增的那一段」。
     *
     * <p>⚠️ <b>不能只看长度</b>:工具调用会让模型跑第二轮,而 Spring AI 的累积器
     * {@code reasoningMap} 是<b>每次模型调用一份</b>(见 {@code OpenAiChatModel#internalStream}),
     * 第二轮的累积值从头开始算 —— 于是第二轮的第一个值可能比第一轮的末尾<b>更短</b>。
     * 只比长度的话,第二轮就会被误判成「没长」而整段丢掉。
     *
     * <p>所以这里比的是<b>前缀</b>:新值是旧值的前缀 → 是同一段推理在长大,取新增部分;
     * 不是前缀 → 是换了一段(新一轮),整段都算新增。
     *
     * @param accumulated 这一帧带的累积值
     * @return 这一帧新增的思考链;没有新增则空串
     */
    private String reasoningDelta(String accumulated) {
        if (accumulated == null || accumulated.isEmpty()) {
            return "";
        }
        if (accumulated.startsWith(lastAccumulated)) {
            if (accumulated.length() == lastAccumulated.length()) {
                // 和上一帧一模一样 → 这一帧没有新的思考内容
                return "";
            }
            String delta = accumulated.substring(lastAccumulated.length());
            lastAccumulated = accumulated;
            return delta;
        }
        // 不是上一帧的前缀 → 换了一段(工具调用的第二轮 / 模型重开一次)→ 整段都是新增
        lastAccumulated = accumulated;
        return accumulated;
    }

    /** metadata 里的 thinking 标记是不是「这段是思考链」 */
    private static boolean isThinking(Map<String, Object> metadata) {
        Object flag = metadata.get(ChatContentSupport.THINKING);
        return Boolean.TRUE.equals(flag) || "true".equalsIgnoreCase(String.valueOf(flag));
    }
}
