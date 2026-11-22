package com.quanxiaoha.xiaohaairobot.support;

import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.model.Generation;

import java.util.List;
import java.util.Map;

/**
 * 统一的「思考过程 / 正文」分流工具 —— 不同协议下 Spring AI 放思考链的位置不同。
 *
 * <p>Anthropic:思考文本在 content 里,靠 {@code metadata["thinking"]} 标记;OpenAI:在 {@code metadata["reasoningContent"]}。
 *
 * <p>⚠️ 非流式下思考 Generation 在前、正文 Generation 在最后,正文取 {@code getResults()} 的最后一个,不能用 {@code getResult()}(第一个)。
 */
public final class ChatContentSupport {

    private ChatContentSupport() {
    }

    /** 单个流式分片:区分「思考」还是「正文」。 */
    public record StreamChunk(String text, boolean thinking) {
    }

    /**
     * 从流式 ChatResponse 中提取文本,并判断它属于思考过程还是正式回答。
     *
     * @return 分片;该帧无内容时返回 null(调用方配合 mapNotNull 跳过)
     */
    public static StreamChunk extractChunk(ChatResponse cr) {
        if (cr == null || cr.getResult() == null || cr.getResult().getOutput() == null) {
            return null;
        }
        AssistantMessage output = cr.getResult().getOutput();
        // ⚠️ metadata 可能为 null(某些 provider 的空帧不带 metadata),不判空直接 .get() 会 NPE。
        Map<String, Object> metadata = output.getMetadata();
        if (metadata == null) {
            metadata = Map.of();
        }

        // —— 情况 1:OpenAI 协议,思考文本在 metadata["reasoningContent"] ——
        Object reasoningObj = metadata.get("reasoningContent");
        if (reasoningObj != null && !String.valueOf(reasoningObj).isBlank()) {
            return new StreamChunk(String.valueOf(reasoningObj), true);
        }

        // —— 情况 2:Anthropic 协议,思考文本在 content 里,靠 metadata["thinking"] 标记识别 ——
        Object thinkingFlag = metadata.get("thinking");
        boolean isThinking = Boolean.TRUE.equals(thinkingFlag)
                || "true".equalsIgnoreCase(String.valueOf(thinkingFlag));

        String text = output.getText();
        if (text == null || text.isEmpty()) {
            // 跳过 message_start / ping / signature 之类的空结果块
            return null;
        }
        return new StreamChunk(text, isThinking);
    }

    /**
     * 同步调用的正文提取。
     *
     * <p>正文取 {@code getResults()} 的最后一个 —— Anthropic 非流式下思考 Generation 排在前面。
     */
    public static String extractAnswer(ChatResponse cr) {
        if (cr == null || cr.getResults() == null || cr.getResults().isEmpty()) {
            return "";
        }
        List<Generation> results = cr.getResults();
        Generation last = results.get(results.size() - 1);
        AssistantMessage output = last.getOutput();
        return (output == null || output.getText() == null) ? "" : output.getText();
    }

    /**
     * 同步响应里被分离出去的思考内容(仅用于服务端日志留痕,不返回给前端)。
     *
     * <p>Anthropic 非流式下,思考 Generation 的特征是 properties 里带 {@code signature}。
     */
    public static String extractThinking(ChatResponse cr) {
        if (cr == null || cr.getResults() == null) {
            return "";
        }
        StringBuilder sb = new StringBuilder();
        for (Generation g : cr.getResults()) {
            AssistantMessage o = g.getOutput();
            if (o == null || o.getMetadata() == null) continue;
            if (!o.getMetadata().containsKey("signature")) continue;
            if (o.getText() != null) {
                sb.append(o.getText());
            }
        }
        return sb.toString();
    }

    /**
     * 取模型的结束原因(stop_reason),例如 {@code end_turn} / {@code max_tokens}。
     *
     * <p>Anthropic 下它挂在最后一个 Generation 上;⚠️ 取 {@code getResults()} 的最后一个,不能用 {@code getResult()},否则非流式路径取不到值,「被 max_tokens 截断」的诊断会丢。拿不到时返回 null(别当成 "max_tokens")。
     */
    public static String extractFinishReason(ChatResponse cr) {
        if (cr == null || cr.getResults() == null || cr.getResults().isEmpty()) {
            return null;
        }
        Generation last = cr.getResults().get(cr.getResults().size() - 1);
        if (last == null || last.getMetadata() == null) {
            return null;
        }
        String reason = last.getMetadata().getFinishReason();
        return (reason == null || reason.isBlank()) ? null : reason;
    }

    /**
     * 取正文;正文为空时直接抛异常。
     *
     * <p>⚠️ 分层取舍:support 层抛 HTTP 异常。本项目所有控制器的错误出口都是 {@code ResponseStatusException},统一在这里抛,错误形状才一致。
     *
     * @param cr 模型响应
     * @return 正文(非空)
     * @throws org.springframework.web.server.ResponseStatusException 正文为空
     */
    public static String requireAnswer(ChatResponse cr) {
        String answer = extractAnswer(cr);
        if (!answer.isBlank()) {
            return answer;
        }
        String reason = extractFinishReason(cr);
        throw new org.springframework.web.server.ResponseStatusException(
                org.springframework.http.HttpStatus.INTERNAL_SERVER_ERROR, emptyAnswerTip(reason));
    }

    /**
     * 「模型没吐出正文」时给前端的诊断说明。
     *
     * <p>典型场景:思考链把 max_tokens 吃光 → stop_reason=max_tokens → 响应里只有 thinking 块,正文为空;前端只监听 {@code event: message} 时完全看不出发生了什么,所以要把原因显式告诉前端。
     *
     * @param finishReason 结束原因,可为 null
     */
    public static String emptyAnswerTip(String finishReason) {
        if ("max_tokens".equalsIgnoreCase(finishReason)) {
            return "⚠️ 模型输出被 max_tokens 截断(思考链吃光了输出预算),本次没有返回正文。"
                    + "请调大 app.models.<provider>.max-tokens,或调小 thinking-budget-tokens。";
        }
        if (finishReason == null || finishReason.isBlank()) {
            return "⚠️ 模型没有返回任何内容,请重试或换一个模型。";
        }
        return "⚠️ 模型没有返回正文(finishReason=" + finishReason + "),请重试或换一个模型。";
    }
}
