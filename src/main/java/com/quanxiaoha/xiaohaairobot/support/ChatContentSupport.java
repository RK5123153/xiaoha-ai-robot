package com.quanxiaoha.xiaohaairobot.support;

import com.quanxiaoha.xiaohaairobot.exception.ModelCallException;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.model.Generation;

import java.lang.reflect.Method;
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

    /** metadata 里放思考链的键 —— OpenAI 协议(DeepSeek / 百炼 等) */
    public static final String REASONING_CONTENT = "reasoningContent";

    /** metadata 里标记「这段文本是思考链」的键 —— Anthropic 协议 */
    public static final String THINKING = "thinking";

    /**
     * 结束原因:<b>厂商把这一轮挂起了</b>(Anthropic 协议的 {@code stop_reason=pause_turn})。
     *
     * <p>⚠️ <b>这不是模型答不出来,是模型被中断了</b>:实测多发生在联网搜索之后 ——
     * 搜索结果已经拿到、模型正在组织答案时被打断,这一轮就以「没有正文」收场。
     *
     * <p>⚠️ <b>协议上的标准处理是「把同一个请求再发一次」</b>(Anthropic 文档里
     * {@code pause_turn} 的含义就是「模型暂停了,重发请求让它继续」)——
     * 所以后端会自动重试(见 {@code SseChatSupport#pump}),用户不用自己再问一遍。
     */
    public static final String FINISH_REASON_PAUSE_TURN = "pause_turn";

    /**
     * metadata 里放 Anthropic 协议思考链全文的键。
     *
     * <p>⚠️ <b>思考链不在 {@code getText()} 里</b>(实测 Spring AI 2.0.1 + MiniMax):
     * 流式过程中每个思考分片都是 {@code text == null}、只有 {@code metadata["thinking"]=true};
     * 整条思考链是在<b>最后一帧</b>才以 {@code metadata["anthropicThinkingContents"]}
     * (一个 List,元素是 Spring AI 内部的 {@code AnthropicThinkingContent} 记录)交出来的。
     *
     * <p>所以 Anthropic 这条路只能「整段拿到」,拿不到增量 ——
     * 增量只有 OpenAI 协议({@code metadata["reasoningContent"]})才有。
     */
    public static final String ANTHROPIC_THINKING_CONTENTS = "anthropicThinkingContents";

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

    /**
     * 单个流式分片:<b>正文增量</b>和<b>思考链增量</b>分开装。
     *
     * <p>⚠️ 为什么是「两个字段」而不是「一个 text + 一个 thinking 布尔」:
     * 一帧里<b>正文和思考链可能同时出现</b> —— OpenAI 协议下,2.0.1 的流式响应
     * 每帧都带着「到目前为止的完整思考链」(见 {@link StreamChunkExtractor}),
     * 而正文从某一帧开始也照样在来。老的「一个 text + 布尔」只能二选一,
     * 同一帧里的思考链会被直接丢掉(而且是静默的,前端只看到思考链少了一截)。
     */
    public record StreamChunk(String text, String reasoning) {

        /** 这一帧有没有正文 */
        public boolean hasText() {
            return text != null && !text.isEmpty();
        }

        /** 这一帧有没有思考链 */
        public boolean hasReasoning() {
            return reasoning != null && !reasoning.isEmpty();
        }

        /** 什么都没有(空帧:message_start / ping / signature) */
        public boolean isEmpty() {
            return !hasText() && !hasReasoning();
        }
    }

    /**
     * 取一次<b>非流式</b>响应里的推理内容。
     *
     * <p>两种协议的位置不一样,这里都认:
     * <ul>
     *   <li>OpenAI 协议:{@code metadata["reasoningContent"]}(非流式下直接就是全文,不用换算);</li>
     *   <li>Anthropic 协议:{@code metadata["anthropicThinkingContents"]}(见
     *       {@link #extractAnthropicThinking})。</li>
     * </ul>
     *
     * @param cr 模型响应
     * @return 推理内容;没有则空串(不是 null)
     */
    public static String extractReasoning(ChatResponse cr) {
        if (cr == null || cr.getResults() == null || cr.getResults().isEmpty()) {
            return "";
        }
        Generation last = cr.getResults().get(cr.getResults().size() - 1);
        if (last == null || last.getOutput() == null) {
            return "";
        }
        Map<String, Object> metadata = last.getOutput().getMetadata();
        if (metadata == null) {
            return "";
        }
        Object reasoning = metadata.get(REASONING_CONTENT);
        if (reasoning != null) {
            return String.valueOf(reasoning);
        }
        String anthropicThinking = extractAnthropicThinking(metadata);
        return (anthropicThinking == null) ? "" : anthropicThinking;
    }

    /**
     * 从 metadata 里挖出 Anthropic 协议的思考链全文。
     *
     * <p>⚠️ <b>为什么用反射</b>:Spring AI 把思考链放在
     * {@code metadata["anthropicThinkingContents"]} 里,那是个
     * {@code List<AnthropicChatModel.AnthropicThinkingContent>} ——
     * 而 {@code AnthropicThinkingContent} 是<b>包级私有</b>的类(不是 public),
     * 拿不到它的类型,只能按「有个叫 thinking() 的取值方法」反射调用。
     *
     * <p>⚠️ <b>为什么不用 {@code getText()}</b>:实测(2026-11-28,Spring AI 2.0.1 + MiniMax):
     * 流式过程中每个思考分片的 {@code getText()} 都是 null ——
     * 思考文本被 Spring AI 攒在内部的 StreamingState 里,整条思考链只在<b>最后一帧</b>
     * 才以这个 metadata 交出来。之前按「思考文本在 content 里」去读 getText(),
     * 读到的永远是空串 —— 思考链就这么整段丢了(前端一个 thinking 事件都收不到)。
     *
     * @param metadata 消息的 metadata
     * @return 思考链全文;没有则 null(区别于「有但为空」)
     */
    public static String extractAnthropicThinking(Map<String, Object> metadata) {
        if (metadata == null) {
            return null;
        }
        Object contents = metadata.get(ANTHROPIC_THINKING_CONTENTS);
        if (!(contents instanceof List<?> list) || list.isEmpty()) {
            return null;
        }
        StringBuilder sb = new StringBuilder();
        for (Object item : list) {
            String text = thinkingTextOf(item);
            if (text != null && !text.isEmpty()) {
                sb.append(text);
            }
        }
        return sb.isEmpty() ? null : sb.toString();
    }

    /**
     * 从 Spring AI 内部的思考链记录里取出思考文本(反射)。
     *
     * @param item {@code AnthropicThinkingContent} 记录
     * @return 思考文本;取不到则 null
     */
    private static String thinkingTextOf(Object item) {
        if (item == null) {
            return null;
        }
        try {
            Method accessor = item.getClass().getMethod("thinking");
            // ⚠️ 必须 setAccessible:true —— 那个类不是 public,不用这一句会 IllegalAccessException
            accessor.setAccessible(true);
            Object value = accessor.invoke(item);
            return (value == null) ? null : String.valueOf(value);
        } catch (ReflectiveOperationException | RuntimeException e) {
            // Spring AI 换了内部结构 → 这一帧取不到思考链,不影响正文
            return null;
        }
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
        throw emptyAnswerException(reason, 1);
    }

    /**
     * 「模型没吐出正文」时抛的异常 —— 同步路径用。
     *
     * @param finishReason 结束原因,可为 null
     * @param attempts     这一轮总共试了几次(用来把「已经重试过」说清楚)
     */
    public static org.springframework.web.server.ResponseStatusException emptyAnswerException(
            String finishReason, int attempts) {
        return new org.springframework.web.server.ResponseStatusException(
                org.springframework.http.HttpStatus.INTERNAL_SERVER_ERROR, emptyAnswerTip(finishReason, attempts));
    }

    /**
     * 这一轮是不是「被厂商挂起了」—— 值得原样重发一次。
     *
     * <p>⚠️ <b>只认 {@code pause_turn}</b>:其它结束原因(比如 {@code max_tokens}、
     * {@code tool_use})重发也没用 —— 前者是预算不够、后者是工具调用没闭合,
     * 原样重发只会再撞一次同样的墙,还白花一次联网搜索的钱。
     *
     * @param finishReason 结束原因,可为 null
     */
    public static boolean isPausedTurn(String finishReason) {
        return FINISH_REASON_PAUSE_TURN.equalsIgnoreCase(finishReason);
    }

    /**
     * 这一轮要不要原样重发一次。
     *
     * <p>两种该重试的情况:
     * <ul>
     *   <li><b>{@code pause_turn}</b> —— 厂商把这一轮挂起了,Anthropic 协议里的标准处理
     *       就是「把同一个请求再发一次」;</li>
     *   <li><b>结束原因拿不到</b> —— 不知道是被挂起还是别的原因,
     *       但一个字都没吐出来,给一次机会总比直接报「没返回内容」强。</li>
     * </ul>
     *
     * <p>⚠️ <b>结束原因已知、且不是 {@code pause_turn} 时一律不重试</b>:
     * {@code max_tokens}(预算不够)、{@code tool_use}(工具调用没闭合)重发只会再撞一次同样的墙,
     * 还白花一次联网搜索的钱。
     *
     * @param finishReason 结束原因,可为 null
     * @param emptyAnswer  这一轮是不是一个字都没吐
     */
    public static boolean shouldRetry(String finishReason, boolean emptyAnswer) {
        if (!emptyAnswer) {
            // 已经吐过正文 → 重发会把那半截重复一遍,那比少答几句更糟
            return false;
        }
        if (isPausedTurn(finishReason)) {
            return true;
        }
        // 结束原因拿不到 —— 有可能是被挂起,只是这个 provider 没把原因带回来
        return finishReason == null || finishReason.isBlank();
    }

    /**
     * 「模型没吐出正文」时给前端的诊断说明。
     *
     * <p>典型场景:思考链把 max_tokens 吃光 → stop_reason=max_tokens → 响应里只有 thinking 块,正文为空;前端只监听 {@code event: message} 时完全看不出发生了什么,所以要把原因显式告诉前端。
     *
     * @param finishReason 结束原因,可为 null
     */
    public static String emptyAnswerTip(String finishReason) {
        return emptyAnswerTip(finishReason, 1);
    }

    /**
     * 「模型没吐出正文」时给前端的诊断说明 —— <b>带上了已经重试过几次</b>。
     *
     * @param finishReason 结束原因,可为 null
     * @param attempts     这一轮总共试了几次(1 = 没重试过)
     */
    public static String emptyAnswerTip(String finishReason, int attempts) {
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
        if (isPausedTurn(finishReason)) {
            // ⚠️ pause_turn = 厂商把这一轮**挂起**了(实测多发生在联网搜索之后:
            //    搜索结果已经拿到、模型正在组织答案时被打断)。
            //    ⚠️ 这里**不能说「换一个模型」** —— 换个模型照样会被挂起,而且用户会白折腾:
            //    同一个问题重发一次,通常就能答出来(实测重试成功率不低)。
            //    后端已经自动重试过了(见 app.chat-retry.pause-turn-attempts),
            //    所以文案里要说明「已经试过几次」,别让用户以为重发一下就能好。
            if (attempts > 1) {
                return "⚠️ 厂商连续 " + attempts + " 次把这一轮挂起了(finishReason=pause_turn,通常是联网搜索之后、"
                        + "模型正在组织答案时被打断),没有返回正文。稍后再问一次通常就能答出来。";
            }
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
