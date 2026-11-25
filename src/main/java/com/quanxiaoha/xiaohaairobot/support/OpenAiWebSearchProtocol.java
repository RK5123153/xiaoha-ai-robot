package com.quanxiaoha.xiaohaairobot.support;

import com.openai.models.chat.completions.ChatCompletionMessage.Annotation;
import com.quanxiaoha.xiaohaairobot.config.ModelCatalogProperties.WebSearchConfig;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.prompt.ChatOptions;
import org.springframework.ai.openai.OpenAiChatOptions;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * OpenAI 兼容协议的联网搜索 —— 往请求体里塞厂商自己的开关。
 *
 * <p>⚠️ <b>开关的名字每个平台都不一样</b>:阿里百炼是 {@code enable_search},
 * 别的平台各有各的写法 —— 换厂商时只改 {@code app.models.<provider>.web-search.body} 里的键名,代码不动。
 */
public class OpenAiWebSearchProtocol implements WebSearchProtocol {

    /** 厂商把搜索结果挂在响应 metadata 的这个 key 上(annotations = 文件/链接引用) */
    static final String SOURCES_KEY = "annotations";

    /**
     * 默认的联网搜索参数 —— 阿里百炼的 {@code enable_search}。
     *
     * <p>yml 里没显式配 {@code web-search.body} 时用它。
     */
    private static final Map<String, Object> DEFAULT_BODY = Map.of("enable_search", true);

    @Override
    public String protocol() {
        return "openai";
    }

    @Override
    public boolean supports(ChatOptions options) {
        return options instanceof OpenAiChatOptions;
    }

    @Override
    public ChatOptions enable(ChatOptions options, WebSearchConfig cfg) {
        OpenAiChatOptions oai = (OpenAiChatOptions) options;
        Map<String, Object> body = new LinkedHashMap<>();
        // ⚠️ extraBody 是「整体替换」不是「追加」:选项里已有的 extraBody 要先拷过来,
        //    否则会把别人(如网关鉴权用的扩展字段)悄悄丢掉。
        if (oai.getExtraBody() != null) {
            body.putAll(oai.getExtraBody());
        }
        if (cfg.getBody() != null && !cfg.getBody().isEmpty()) {
            body.putAll(cfg.getBody());
        }
        else {
            body.putAll(DEFAULT_BODY);
        }
        return oai.mutate().extraBody(body).build();
    }

    @Override
    public List<ChatSource> sourcesOf(ChatResponse response) {
        if (response == null || response.getMetadata() == null) {
            return List.of();
        }
        Object raw = response.getMetadata().get(SOURCES_KEY);
        if (!(raw instanceof List<?> list)) {
            return List.of();
        }
        return list.stream()
                .filter(Annotation.class::isInstance)
                .map(Annotation.class::cast)
                .map(a -> a.urlCitation())
                .filter(c -> c != null && c.url() != null && !c.url().isBlank())
                .map(c -> new ChatSource(c.title(), c.url()))
                .toList();
    }
}
