package com.quanxiaoha.xiaohaairobot.support;

import com.quanxiaoha.xiaohaairobot.config.ModelCatalogProperties.ProviderConfig;
import com.quanxiaoha.xiaohaairobot.config.ModelCatalogProperties.WebSearchConfig;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.prompt.ChatOptions;
import org.springframework.http.HttpStatus;
import org.springframework.web.server.ResponseStatusException;

import java.util.List;

/**
 * 联网搜索 —— 把「本次请求要不要联网搜」落到请求参数上,并把搜到的来源读回来。
 *
 * <p>⚠️ <b>不同厂商的联网搜索是两套完全不同的机制</b>,按协议分派:
 * <ul>
 *   <li><b>OpenAI 兼容协议</b>(阿里百炼等):往请求体里塞厂商自己的开关 ——
 *       {@code extraBody = {"enable_search": true}}。Spring AI 的 {@code OpenAiChatOptions.extraBody}
 *       会被原样拼进 JSON 请求体(见 {@code OpenAiChatModel} 里 {@code additionalBodyProperties} 那一段)。</li>
 *   <li><b>Anthropic 协议</b>(MiniMax 走的):用 Anthropic 原生的 web search 服务端工具 ——
 *       {@code AnthropicChatOptions.webSearchTool},搜索由厂商服务端托管,答案里带引用。</li>
 * </ul>
 * 具体的做法在 {@link WebSearchProtocol} 的各个实现里(策略模式):加一个新协议 = 加一个类。
 *
 * <p>⚠️ <b>不支持的模型直接 400,不静默降级</b>:静默降级(照常回答、只是没搜)会让用户以为
 * 「搜过了」,拿到的却是模型的过时知识 —— 比报错更难发现。
 */
public final class WebSearchSupport {

    /** 各协议的联网搜索策略(加新协议往这儿加一行) */
    private static final List<WebSearchProtocol> PROTOCOLS = List.of(
            new OpenAiWebSearchProtocol(),
            new AnthropicWebSearchProtocol());

    private WebSearchSupport() {
    }

    /**
     * 把联网搜索开关落到本次请求的选项上。
     *
     * <p>入参必须是「已经从模型默认选项 mutate 出来」的选项(见 {@code PromptOptionsSupport#merge}),
     * 不能是 {@code new ChatOptions()} —— 那样 model / api_key / max_tokens 全丢,请求直接废掉。
     *
     * @param options  本次请求生效中的选项
     * @param cfg      该 provider 的配置(拿 {@code web-search} 节点)
     * @param enabled  本次请求要不要联网搜索
     * @param provider provider 名(拼错误信息用)
     * @param model    模型 ID(拼错误信息用)
     * @return 生效中的选项(没开联网搜索时原样返回)
     * @throws ResponseStatusException 模型不支持联网搜索(400)
     */
    public static ChatOptions apply(ChatOptions options,
                                    ProviderConfig cfg,
                                    boolean enabled,
                                    String provider,
                                    String model) {
        if (!enabled) {
            // 不联网搜索 = 什么都不用改
            return options;
        }

        WebSearchConfig ws = (cfg == null) ? null : cfg.getWebSearch();
        if (ws == null || !Boolean.TRUE.equals(ws.getEnabled())) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, String.format(
                    "模型「%s」不支持联网搜索:provider '%s' 没有开启 app.models.%s.web-search.enabled。"
                            + "请换一个支持联网搜索的模型,或者把 networkSearch 置为 false。",
                    model, provider, provider));
        }

        WebSearchProtocol protocol = PROTOCOLS.stream()
                .filter(p -> p.supports(options))
                .findFirst()
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.BAD_REQUEST, String.format(
                        "模型「%s」(%s)的协议暂不支持联网搜索(本项目只适配了 OpenAI 兼容协议和 Anthropic 协议)。",
                        model, provider)));

        return protocol.enable(options, ws);
    }

    /**
     * 从模型响应里取出这次联网搜索的来源。
     *
     * <p>⚠️ 来源挂在<b>响应级</b>的 metadata 上,不是消息 metadata —— 而且往往挂在一个
     * 「没有正文」的 chunk 上(那个 chunk 会被正文过滤器丢掉),所以要在丢之前捞。
     *
     * <p>各协议都试一遍,谁认出来算谁的(协议不匹配的策略直接返回空列表)。
     *
     * @param response 模型响应(可以是 null)
     * @return 来源列表(没联网 / 厂商没回来源 → 空列表)
     */
    public static List<ChatSource> sourcesOf(ChatResponse response) {
        if (response == null) {
            return List.of();
        }
        for (WebSearchProtocol protocol : PROTOCOLS) {
            List<ChatSource> sources = protocol.sourcesOf(response);
            if (!sources.isEmpty()) {
                return sources;
            }
        }
        return List.of();
    }
}
