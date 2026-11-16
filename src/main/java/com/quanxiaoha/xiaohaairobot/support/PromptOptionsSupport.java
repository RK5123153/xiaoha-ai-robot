package com.quanxiaoha.xiaohaairobot.support;

import org.springframework.ai.chat.model.ChatModel;
import org.springframework.ai.chat.prompt.ChatOptions;
import org.springframework.http.HttpStatus;
import org.springframework.web.server.ResponseStatusException;

/**
 * 本次请求的采样参数怎么算 —— 在模型默认选项上叠加调用方指定的参数。
 *
 * <p><b>为什么抽出来</b>:{@code /v3/ai/**} 和 {@code /v9/ai/**} 两条路径各写了一份
 * {@code mergeOptions},逻辑几乎一样 —— 但<b>多模态那份漏了「思考预算校验」</b>
 * (同一个坑在一条路径堵了、在另一条路径没堵)。
 * 抽到一处,以后要加规则只改这一处。
 *
 * <p>⚠️ <b>必须从模型默认选项 mutate 一份再改</b>:{@code new ChatOptions()} 是空选项,
 * 塞进 Prompt 后会把 model / api_key / max_tokens 全丢掉,请求直接废掉。
 */
public final class PromptOptionsSupport {

    private PromptOptionsSupport() {
    }

    /**
     * 在模型默认选项的基础上叠加本次请求指定的采样参数。
     *
     * @param chatModel     模型(提供默认选项)
     * @param thinkingBudget 该 provider 的思考预算(Anthropic 才有;null / 0 = 没开思考链)
     * @param temperature   本次请求的温度(null = 不覆盖)
     * @param maxTokens     本次请求的输出上限(null = 不覆盖)
     * @return 生效中的选项
     * @throws ResponseStatusException maxTokens 小于等于思考预算(400)
     */
    public static ChatOptions merge(ChatModel chatModel, Long thinkingBudget,
                                     Double temperature, Integer maxTokens) {
        ChatOptions.Builder<?> builder = chatModel.getOptions().mutate();
        if (temperature != null) {
            builder.temperature(temperature);
        }
        if (maxTokens != null) {
            // ⚠️ max_tokens 是「思考 + 正文」的<b>总预算</b>。Anthropic 开了 extended thinking 时,
            //    如果本次请求把 max_tokens 改到小于等于思考预算,模型会把额度全用来思考,
            //    一个字正文都不吐(stop_reason=max_tokens)—— 这里提前拦下来,报 400 说明原因。
            if (thinkingBudget != null && thinkingBudget > 0 && thinkingBudget >= maxTokens) {
                throw new ResponseStatusException(HttpStatus.BAD_REQUEST, String.format(
                        "maxTokens=%d 太小了:该 provider 开着思考链,思考预算就是 %d tokens,"
                                + "而 max_tokens 是「思考 + 正文」的总预算,必须比思考预算大,"
                                + "否则模型会把额度全用来思考、正文一个字都不吐。",
                        maxTokens, thinkingBudget));
            }
            builder.maxTokens(maxTokens);
        }
        return builder.build();
    }
}
