package com.quanxiaoha.xiaohaairobot.support;

import com.quanxiaoha.xiaohaairobot.exception.ModelCallException;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.model.Generation;

import java.util.List;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 统一的「思考过程 / 正文」分流工具 —— 不同协议下 Spring AI 放思考链的位置不同。
 *
 * <p>Anthropic:思考文本在 content 里,靠 {@code metadata["thinking"]} 标记;OpenAI:在 {@code metadata["reasoningContent"]}。
 *
 * <p>⚠️ 非流式下思考 Generation 在前、正文 Generation 在最后,正文取 {@code getResults()} 的最后一个,不能用 {@code getResult()}(第一个)。
 */
public final class ChatContentSupport {

    /**
     * 从厂商的 JSON 报错里抠出 {@code "message":"..."} 那一段。
     *
     * <p>只认最外层的 {@code message} 字段:厂商的报错外层结构通常是
     * {@code {"type":"error","error":{...,"message":"..."},"request_id":"..."}},
     * 外层的 {@code type} 是「error」,不是人话,别抓错。
     */
    private static final Pattern VENDOR_MESSAGE = Pattern.compile("\"message\"\\s*:\\s*\"([^\"]*)\"");

    /**
     * 厂商<b>内容安全拦截</b>的报错 —— 原文长这样:
     * <pre>{@code output new_sensitive (1027)}</pre>
     *
     * <p>后面的词是厂商内部的错误码,用户看不懂,也不知道该改什么。
     * 这类错误有个共性:<b>跟「用哪个模型」没关系</b> —— 换个模型照样被拦,
     * 所以不能再附「可用模型:xxx」,那是把人往错的方向引。
     */
    private static final Pattern CONTENT_BLOCKED =
            Pattern.compile("sensitive|unsafe|content_filter|违规|敏感", Pattern.CASE_INSENSITIVE);

    /**
     * 被拦的是<b>提问</b>还是<b>回答</b> —— 原文里 {@code input} / {@code output} 那一段。
     *
     * <p>两者的建议不一样:提问被拦 = 换个问法;回答被拦 = 换个问法或关掉联网搜索
     * (联网搜索带回来的内容最容易触发拦截)。
     */
    private static final Pattern BLOCKED_SIDE =
            Pattern.compile("\\b(input|output)\\b", Pattern.CASE_INSENSITIVE);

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

        // —— 情况 1:Anthropic 协议,思考文本在 content 里,靠 metadata["thinking"] 标记识别 ——
        Object thinkingFlag = metadata.get("thinking");
        boolean isThinking = Boolean.TRUE.equals(thinkingFlag)
                || "true".equalsIgnoreCase(String.valueOf(thinkingFlag));

        String text = output.getText();
        if (text != null && !text.isEmpty()) {
            // ⚠️ 正文优先:OpenAI 协议有可能在同一个分片里同时带 reasoning_content 和 content。
            //    早先的写法是「看到 reasoning_content 就直接返回它」—— 同一分片里的正文就被丢了
            //    (前端少看到一句话,而且是静默的,极难排查)。
            //    思考链是「有则更好」,正文才是不能丢的,所以正文优先。
            return new StreamChunk(text, isThinking);
        }

        // —— 情况 2:OpenAI 协议,思考文本单独放在 metadata["reasoningContent"] 里 ——
        Object reasoningObj = metadata.get("reasoningContent");
        if (reasoningObj != null && !String.valueOf(reasoningObj).isBlank()) {
            return new StreamChunk(String.valueOf(reasoningObj), true);
        }

        // 跳过 message_start / ping / signature 之类的空结果块
        return null;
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
     * <p>⚠️ 分层取舍:support 层抛 HTTP 异常。模型调用这条链路的错误出口统一是 {@code ResponseStatusException}(全局 advice 会把 {@code BizException} 也转成同一种形状),统一在这里抛,错误形状才一致。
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
        if ("tool_use".equalsIgnoreCase(finishReason)) {
            // ⚠️ 开了工具时,模型的第一轮就是「发起工具调用」—— 这一轮没有正文是**正常**的,
            //    工具结果回来后它还会再跑一轮。真到了这里,说明工具调用没能闭合。
            return "⚠️ 模型这一轮只发出了工具调用、没有给出回答(工具调用没能闭合)。"
                    + "请重试,或者检查要用的工具是不是不可用。";
        }
        if ("pause_turn".equalsIgnoreCase(finishReason)) {
            // ⚠️ pause_turn = 厂商把这一轮**挂起**了(实测多发生在联网搜索之后:
            //    搜索结果已经拿到、模型正在组织答案时被打断)。
            //    ⚠️ 这里**不能说「换一个模型」** —— 换个模型照样会被挂起,而且用户会白折腾:
            //    同一个问题重发一次,通常就能答出来(实测重试成功率不低)。
            return "⚠️ 厂商把这一轮挂起了(finishReason=pause_turn,通常是联网搜索之后、"
                    + "模型正在组织答案时被打断),没有返回正文。重新问一次通常就能答出来。";
        }
        if (finishReason == null || finishReason.isBlank()) {
            return "⚠️ 模型没有返回任何内容,请重试或换一个模型。";
        }
        return "⚠️ 模型没有返回正文(finishReason=" + finishReason + "),请重试或换一个模型。";
    }

    /**
     * 把厂商的报错翻译成一句能直接看的话。
     *
     * <p>厂商异常的消息长这样:
     * <pre>{@code 400: {"type":"error","error":{"type":"invalid_request_error","message":"invalid params, unknown model 'x' (2013)"},"request_id":"..."}}</pre>
     * —— 真正有用的只有 {@code message} 那一段,其余是给机器看的。这里把那段抠出来,
     * 前缀去掉,免得前端收到一坨 JSON。
     *
     * @param ex 异常
     * @return 一句话说明
     */
    public static String errorTip(Throwable ex) {
        if (ex == null) {
            return "调用模型失败。";
        }
        // 我们自己包装过的:消息已经是整理好的中文,直接用
        if (ex instanceof ModelCallException mce) {
            return mce.getMessage();
        }
        String raw = ex.getMessage();
        if (raw == null || raw.isBlank()) {
            return "调用模型失败:" + ex.getClass().getSimpleName();
        }
        // 先把厂商 JSON 外壳剥掉,只剩 message 那一段
        Matcher m = VENDOR_MESSAGE.matcher(raw);
        String vendorMsg = m.find() ? m.group(1)
                : raw.replaceFirst("^\\d{3}:\\s*", "").trim();
        // ⚠️ 内容安全拦截要单独处理:厂商给的是内部错误码(output new_sensitive (1027) 之类),
        //    用户看不懂,也不知道该改什么 —— 翻成人话,并说清楚下一步怎么走
        if (isContentBlocked(ex)) {
            return contentBlockedTip(vendorMsg);
        }
        return "调用模型失败:" + vendorMsg;
    }

    /**
     * 这次报错是不是厂商的<b>内容安全拦截</b>。
     *
     * <p>⚠️ 判出来是有用的:内容拦截跟「用哪个模型」没关系 —— 同一个 provider 下的模型
     * 全都会被拦。再附一句「可用模型:MiniMax-M3、…」只会把用户引到错误的路上
     * (他会以为换个模型就能答出来,于是连着换好几次,次次都失败)。
     *
     * @param ex 异常(会顺着 cause 链往上找,最多 5 层)
     * @return true = 是内容安全拦截
     */
    public static boolean isContentBlocked(Throwable ex) {
        Throwable cur = ex;
        for (int depth = 0; cur != null && depth < 5; depth++) {
            String msg = cur.getMessage();
            if (msg != null && CONTENT_BLOCKED.matcher(msg).find()) {
                return true;
            }
            cur = cur.getCause();
        }
        return false;
    }

    /**
     * 内容安全拦截 → 一句能照着改的话。
     *
     * @param vendorMsg 厂商 message 那一段(已经剥掉 JSON 外壳)
     */
    private static String contentBlockedTip(String vendorMsg) {
        Matcher side = BLOCKED_SIDE.matcher(vendorMsg);
        boolean isInput = side.find() && "input".equalsIgnoreCase(side.group(1));
        if (isInput) {
            return "⚠️ 这个问题触发了模型服务商的内容安全策略,换个问法再试一次。";
        }
        return "⚠️ 这次回答被模型服务商的内容安全策略拦截了"
                + "(模型生成的内容涉及服务商限制的话题)。"
                + "换个问法试试,或者关掉「联网搜索」再问一次 —— 搜回来的内容最容易触发拦截。";
    }
}
