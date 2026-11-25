package com.quanxiaoha.xiaohaairobot.support;

import com.quanxiaoha.xiaohaairobot.config.ModelCatalogProperties.WebSearchConfig;
import org.springframework.ai.anthropic.AnthropicChatOptions;
import org.springframework.ai.anthropic.AnthropicWebSearchResult;
import org.springframework.ai.anthropic.AnthropicWebSearchTool;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.prompt.ChatOptions;

import java.util.List;

/**
 * Anthropic 协议的联网搜索 —— 挂 Anthropic 原生的 web search 服务端工具。
 *
 * <p>⚠️ <b>MiniMax 也走这一条</b>:它的 Anthropic 兼容端点({@code /anthropic/v1/messages})
 * 原生支持这个工具({@code {"type":"web_search_20260209","name":"web_search"}}),
 * 搜索在厂商服务端完成,返回的正文是「查过网」的答案,并附带来源列表。
 * 早先以为「MiniMax 用不了、套不上 {@code AnthropicChatOptions}」—— 实测是错的,已推翻。
 *
 * <p>搜索是<b>按量计费</b>的,一次回答搜几次由 {@code max-uses} 控制。
 */
public class AnthropicWebSearchProtocol implements WebSearchProtocol {

    /** 厂商把搜索结果挂在响应 metadata 的这个 key 上 */
    static final String SOURCES_KEY = "web-search-results";

    @Override
    public String protocol() {
        return "anthropic";
    }

    @Override
    public boolean supports(ChatOptions options) {
        return options instanceof AnthropicChatOptions;
    }

    @Override
    public ChatOptions enable(ChatOptions options, WebSearchConfig cfg) {
        AnthropicChatOptions ant = (AnthropicChatOptions) options;
        AnthropicWebSearchTool.Builder tool = AnthropicWebSearchTool.builder();
        if (cfg.getMaxUses() != null && cfg.getMaxUses() > 0) {
            tool.maxUses(cfg.getMaxUses().longValue());
        }
        // ⚠️ mutate() 会保留其余参数(model / max_tokens / thinking 预算),别自己 new 一个
        return ant.mutate().webSearchTool(tool.build()).build();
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
                .filter(AnthropicWebSearchResult.class::isInstance)
                .map(AnthropicWebSearchResult.class::cast)
                .map(r -> new ChatSource(r.title(), r.url()))
                .filter(s -> s.url() != null && !s.url().isBlank())
                .toList();
    }
}
