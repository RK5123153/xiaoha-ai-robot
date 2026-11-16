package com.quanxiaoha.xiaohaairobot.support;

import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.model.Generation;

import java.util.List;
import java.util.Map;

/**
 * 统一的「思考过程 / 正文」分流工具。
 *
 * <p><b>背景</b>:不同 provider 协议下,Spring AI 把「模型思考链」放到不同位置,
 * 本项目同时接了 Anthropic 协议(minimax)和 OpenAI 协议(deepseek 等),需要统一处理。
 *
 * <p><b>Anthropic 协议</b>(依据 {@code AnthropicChatModel} 源码):
 * <table border="1">
 *   <caption>流式(每个 delta 一个 ChatResponse)</caption>
 *   <tr><th>delta 类型</th><th>content</th><th>metadata(properties)</th></tr>
 *   <tr><td>text</td><td>正文片段</td><td>空</td></tr>
 *   <tr><td>thinking</td><td>思考片段</td><td>{@code {"thinking": true}}</td></tr>
 *   <tr><td>signature</td><td>空</td><td>{@code {"signature": ...}}</td></tr>
 * </table>
 * 非流式(一个 ChatResponse 多个 Generation):
 * <ul>
 *   <li>思考 Generation —— content 是思考文本,properties 是 {@code {"signature": ...}},<b>排在前面</b></li>
 *   <li>正文 Generation —— content 是正文文本,<b>永远是最后一个</b></li>
 * </ul>
 *
 * <p><b>OpenAI 协议</b>:思考文本放在 {@code metadata["reasoningContent"]}(camelCase),
 * content 里始终是干净正文。
 *
 * <p>⚠️ 非流式下**不能用 {@code getResult()}** 取正文 —— 它返回第一个 Generation,开 thinking 时那是思考内容。
 * 必须用 {@code getResults()} 的最后一个。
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
        // ⚠️ metadata 可能为 null(某些 provider 的空帧不带 metadata)——
        //    这里之前没判空,直接 .get() 就是 NPE。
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
     * <p>Anthropic 非流式响应里,思考 Generation 排在前面、正文 Generation 排在最后,
     * 所以正文取 {@code getResults()} 的最后一个,而不是 {@code getResult()}(第一个)。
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
     * <p>Anthropic 协议下这个值挂在<b>最后一个</b> Generation 上
     * (非流式响应里,思考 Generation 排在前面、正文 Generation 排在最后,
     * finish_reason 跟着最后一个走)。
     * ⚠️ 之前这里用的是 {@code getResult()}(<b>第一个</b> Generation)——
     *    和本类自己的注释「非流式下不能用 getResult()」自相矛盾,
     *    非流式路径下会取不到值(取成 null),于是「被 max_tokens 截断」这个诊断信息丢了。
     *
     * <p>拿不到时返回 null(别把它当成 "max_tokens",两者含义完全不同)。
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
     * 取正文;正文为空时直接抛异常 —— 各条对话路径的「模型没吐出正文」都是这 5 行,
     * 抽到这里省掉 6 份重复。
     *
     * <p>⚠️ 分层上的取舍:support 层抛了 HTTP 异常。本项目所有控制器的错误出口
     * 都是 {@code ResponseStatusException},统一在这里抛,错误形状才一致。
     * (真要严格分层,应该抛业务异常,由 {@code @RestControllerAdvice} 翻译成 HTTP 状态码。)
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
     * <p>典型场景:思考链把 max_tokens 吃光 → stop_reason=max_tokens → 响应里只有 thinking 块,
     * 正文为空。前端如果只监听 {@code event: message},表现就是「空气泡」,完全看不出发生了什么,
     * 所以这里要把原因显式告诉前端。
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
