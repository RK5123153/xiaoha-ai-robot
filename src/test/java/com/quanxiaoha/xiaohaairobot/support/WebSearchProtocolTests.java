package com.quanxiaoha.xiaohaairobot.support;

import com.quanxiaoha.xiaohaairobot.config.ModelCatalogProperties.WebSearchConfig;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.ai.anthropic.AnthropicChatOptions;
import org.springframework.ai.anthropic.AnthropicWebSearchResult;
import org.springframework.ai.chat.metadata.ChatResponseMetadata;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.prompt.ChatOptions;
import org.springframework.ai.openai.OpenAiChatOptions;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 联网搜索的各协议策略(请求侧怎么打开、响应侧怎么读回来源)。
 *
 * <p>钉的是两件事:
 * <ol>
 *   <li><b>请求侧</b>:开关落到正确的位置,且不能把 model / max_tokens 这些参数弄丢;</li>
 *   <li><b>响应侧</b>:来源挂在<b>响应级</b>的 metadata 上(不是消息 metadata),
 *       而且要能认出「这次没联网」的空响应。</li>
 * </ol>
 */
class WebSearchProtocolTests {

    @Test
    @DisplayName("Anthropic 协议:挂上原生的 web search 服务端工具(MiniMax 走的也是这条)")
    void anthropicEnablesServerTool() {
        AnthropicChatOptions options = AnthropicChatOptions.builder()
                .model("MiniMax-M3")
                .maxTokens(32768)
                .build();
        WebSearchConfig cfg = new WebSearchConfig();
        cfg.setEnabled(true);
        cfg.setMaxUses(3);

        ChatOptions result = new AnthropicWebSearchProtocol().enable(options, cfg);

        AnthropicChatOptions ant = (AnthropicChatOptions) result;
        assertTrue(ant.getWebSearchTool() != null, "应该挂上 web search 工具");
        assertEquals(3L, ant.getWebSearchTool().getMaxUses());
        assertEquals(32768, ant.getMaxTokens(), "开搜索不能把 max_tokens 弄丢");
        assertEquals("MiniMax-M3", ant.getModel());
    }

    @Test
    @DisplayName("Anthropic 协议:从响应 metadata 里读回来源(标题 + 链接)")
    void anthropicReadsSources() {
        ChatResponse response = new ChatResponse(List.of(),
                ChatResponseMetadata.builder()
                        .keyValue("web-search-results", List.of(
                                new AnthropicWebSearchResult("腾讯电竞", "https://lol.qq.com/news/1", "2025/07/07"),
                                new AnthropicWebSearchResult("新浪", "https://sina.com.cn/x", null)))
                        .build());

        List<ChatSource> sources = new AnthropicWebSearchProtocol().sourcesOf(response);

        assertEquals(2, sources.size());
        assertEquals("腾讯电竞", sources.get(0).title());
        assertEquals("https://lol.qq.com/news/1", sources.get(0).url());
        assertEquals("https://sina.com.cn/x", sources.get(1).url());
    }

    @Test
    @DisplayName("OpenAI 兼容协议:开关写进 extraBody,且不丢已有扩展字段")
    void openAiEnablesViaExtraBody() {
        OpenAiChatOptions options = OpenAiChatOptions.builder()
                .model("qwen3.5-omni-flash")
                .extraBody(Map.of("x-trace-id", "abc"))
                .build();
        WebSearchConfig cfg = new WebSearchConfig();
        cfg.setEnabled(true);

        ChatOptions result = new OpenAiWebSearchProtocol().enable(options, cfg);

        OpenAiChatOptions oai = (OpenAiChatOptions) result;
        assertEquals(Boolean.TRUE, oai.getExtraBody().get("enable_search"));
        assertEquals("abc", oai.getExtraBody().get("x-trace-id"), "已有的扩展字段不能丢");
    }

    @Test
    @DisplayName("没联网 / 厂商没回来源 → 空列表(不是 null)")
    void emptyWhenNoSources() {
        AnthropicWebSearchProtocol protocol = new AnthropicWebSearchProtocol();

        assertTrue(protocol.sourcesOf(null).isEmpty());
        assertTrue(protocol.sourcesOf(new ChatResponse(List.of())).isEmpty());
        assertTrue(WebSearchSupport.sourcesOf(null).isEmpty());
    }

    @Test
    @DisplayName("两个协议互不串味:OpenAI 的策略认不出 Anthropic 的来源")
    void protocolsDoNotCrossTalk() {
        ChatResponse response = new ChatResponse(List.of(),
                ChatResponseMetadata.builder()
                        .keyValue("web-search-results", List.of(
                                new AnthropicWebSearchResult("腾讯电竞", "https://lol.qq.com/news/1", null)))
                        .build());

        assertTrue(new OpenAiWebSearchProtocol().sourcesOf(response).isEmpty(),
                "OpenAI 的策略不该认出 Anthropic 的来源");
        assertFalse(WebSearchSupport.sourcesOf(response).isEmpty(),
                "但 WebSearchSupport 挨个试,总能认出来");
    }
}
