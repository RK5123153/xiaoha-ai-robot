package com.quanxiaoha.xiaohaairobot.support;

import com.quanxiaoha.xiaohaairobot.config.ModelCatalogProperties.ProviderConfig;
import com.quanxiaoha.xiaohaairobot.config.ModelCatalogProperties.WebSearchConfig;
import org.springframework.ai.anthropic.AnthropicChatOptions;
import org.springframework.ai.anthropic.AnthropicWebSearchTool;
import org.springframework.ai.chat.prompt.ChatOptions;
import org.springframework.ai.openai.OpenAiChatOptions;
import org.springframework.http.HttpStatus;
import org.springframework.web.server.ResponseStatusException;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * 联网搜索 —— 把「本次请求要不要联网搜」落到请求参数上。
 *
 * <p>⚠️ <b>不同厂商的联网搜索是两套完全不同的机制</b>,这里按 provider 的 type 分派:
 * <ul>
 *   <li><b>OpenAI 兼容协议</b>(阿里百炼等):往请求体里塞厂商自己的开关 ——
 *       {@code extraBody = {"enable_search": true}}。Spring AI 的 {@code OpenAiChatOptions.extraBody}
 *       会被原样拼进 JSON 请求体(见 {@code OpenAiChatModel} 里 {@code additionalBodyProperties} 那一段)。</li>
 *   <li><b>Anthropic 协议</b>:用 Anthropic 原生的 web search 工具 ——
 *       {@code AnthropicChatOptions.webSearchTool},搜索由厂商服务端托管,答案里带引用。</li>
 * </ul>
 *
 * <p>⚠️ <b>不支持的模型直接 400,不静默降级</b>:静默降级(照常回答、只是没搜)会让用户以为
 * 「搜过了」,拿到的却是模型的过时知识 —— 比报错更难发现。
 */
public final class WebSearchSupport {

    /**
     * OpenAI 兼容协议的默认联网搜索参数 —— 阿里百炼的 {@code enable_search}。
     *
     * <p>yml 里没显式配 {@code web-search.body} 时用它。
     */
    private static final Map<String, Object> DEFAULT_OPENAI_BODY = Map.of("enable_search", true);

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

        // —— OpenAI 兼容协议:往请求体里塞厂商的开关 ——
        if (options instanceof OpenAiChatOptions oai) {
            Map<String, Object> body = new LinkedHashMap<>();
            // ⚠️ extraBody 是「整体替换」不是「追加」:选项里已有的 extraBody 要先拷过来,
            //    否则会把别人(如网关鉴权用的扩展字段)悄悄丢掉。
            if (oai.getExtraBody() != null) {
                body.putAll(oai.getExtraBody());
            }
            if (ws.getBody() != null && !ws.getBody().isEmpty()) {
                body.putAll(ws.getBody());
            }
            else {
                body.putAll(DEFAULT_OPENAI_BODY);
            }
            return oai.mutate().extraBody(body).build();
        }

        // —— Anthropic 协议:用原生的 web search 工具 ——
        if (options instanceof AnthropicChatOptions ant) {
            AnthropicWebSearchTool.Builder tool = AnthropicWebSearchTool.builder();
            if (ws.getMaxUses() != null && ws.getMaxUses() > 0) {
                tool.maxUses(ws.getMaxUses().longValue());
            }
            return ant.mutate().webSearchTool(tool.build()).build();
        }

        throw new ResponseStatusException(HttpStatus.BAD_REQUEST, String.format(
                "模型「%s」(%s)的协议暂不支持联网搜索(本项目只适配了 OpenAI 兼容协议和 Anthropic 协议)。",
                model, provider));
    }
}
