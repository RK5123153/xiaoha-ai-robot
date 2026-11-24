package com.quanxiaoha.xiaohaairobot.support;

import com.quanxiaoha.xiaohaairobot.config.ModelCatalogProperties;
import com.quanxiaoha.xiaohaairobot.config.ModelCatalogProperties.ProviderConfig;
import com.quanxiaoha.xiaohaairobot.config.ModelCatalogProperties.WebSearchConfig;
import com.quanxiaoha.xiaohaairobot.model.vo.chat.AiChatReqVO;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.ai.anthropic.AnthropicChatOptions;
import org.springframework.ai.chat.prompt.ChatOptions;
import org.springframework.ai.openai.OpenAiChatOptions;
import org.springframework.web.server.ResponseStatusException;

import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * {@link WebSearchSupport} + {@link AiChatReqVO} 的单元测试 —— 不起 Spring 上下文,不连数据库,不烧 token。
 *
 * <p>覆盖:「不联网」时选项原样不动;provider 没开联网搜索 → 400(不静默降级);
 * OpenAI 兼容协议 → 请求体里塞 enable_search;Anthropic 协议 → 挂原生 web search 工具。
 */
class WebSearchSupportTests {

    /** 一个 OpenAI 兼容协议的 provider(百炼那种) */
    private static ProviderConfig openAiProvider(boolean webSearchEnabled, Map<String, Object> body) {
        ProviderConfig cfg = new ProviderConfig();
        cfg.setType("openai");
        cfg.setDefaultModel("qwen3.5-omni-flash");
        if (webSearchEnabled) {
            WebSearchConfig ws = new WebSearchConfig();
            ws.setEnabled(true);
            if (body != null) {
                ws.setBody(body);
            }
            cfg.setWebSearch(ws);
        }
        return cfg;
    }

    /** 一个 Anthropic 协议的 provider(MiniMax 那种) */
    private static ProviderConfig anthropicProvider(boolean webSearchEnabled, Integer maxUses) {
        ProviderConfig cfg = new ProviderConfig();
        cfg.setType("anthropic");
        cfg.setDefaultModel("MiniMax-M3");
        if (webSearchEnabled) {
            WebSearchConfig ws = new WebSearchConfig();
            ws.setEnabled(true);
            ws.setMaxUses(maxUses);
            cfg.setWebSearch(ws);
        }
        return cfg;
    }

    @Test
    @DisplayName("不开联网搜索 → 选项一个字节都不动")
    void disabledKeepsOptions() {
        OpenAiChatOptions options = OpenAiChatOptions.builder()
                .model("qwen3.5-omni-flash")
                .temperature(0.7)
                .build();

        ChatOptions result = WebSearchSupport.apply(options, openAiProvider(true, null), false,
                "bailian", "qwen3.5-omni-flash");

        assertEquals(options, result, "不联网搜索时不该改任何参数");
        assertNull(((OpenAiChatOptions) result).getExtraBody());
    }

    @Test
    @DisplayName("provider 没开联网搜索 → 400,并说清是哪个模型、哪个 provider")
    void unsupportedProviderIsRejected() {
        OpenAiChatOptions options = OpenAiChatOptions.builder().model("MiniMax-M3").build();

        ResponseStatusException e = assertThrows(ResponseStatusException.class,
                () -> WebSearchSupport.apply(options, anthropicProvider(false, null), true,
                        "minimax", "MiniMax-M3"));

        assertEquals(400, e.getStatusCode().value());
        assertTrue(e.getReason().contains("MiniMax-M3"), "报错要点名模型:" + e.getReason());
        assertTrue(e.getReason().contains("minimax"), "报错要点名 provider:" + e.getReason());
        assertTrue(e.getReason().contains("web-search"), "报错要说明去配哪个开关:" + e.getReason());
    }

    @Test
    @DisplayName("provider 压根没配 web-search 节点 → 同样 400")
    void missingConfigIsRejected() {
        ProviderConfig cfg = new ProviderConfig();
        cfg.setType("openai");
        OpenAiChatOptions options = OpenAiChatOptions.builder().model("ds-chat").build();

        ResponseStatusException e = assertThrows(ResponseStatusException.class,
                () -> WebSearchSupport.apply(options, cfg, true, "deepseek", "ds-chat"));

        assertEquals(400, e.getStatusCode().value());
    }

    @Test
    @DisplayName("OpenAI 兼容协议 → 请求体里带上 enable_search")
    void openAiGetsExtraBody() {
        OpenAiChatOptions options = OpenAiChatOptions.builder()
                .model("qwen3.5-omni-flash")
                .temperature(0.7)
                .maxTokens(4096)
                .build();

        ChatOptions result = WebSearchSupport.apply(options, openAiProvider(true, null), true,
                "bailian", "qwen3.5-omni-flash");

        OpenAiChatOptions oai = (OpenAiChatOptions) result;
        assertEquals(Boolean.TRUE, oai.getExtraBody().get("enable_search"),
                "百炼的联网搜索开关应写进 extraBody");
        // ⚠️ 别的参数不能被顺手弄丢:模型名 / 温度 / max_tokens 都是厂商认的
        assertEquals("qwen3.5-omni-flash", oai.getModel());
        assertEquals(0.7, oai.getTemperature());
        assertEquals(4096, oai.getMaxTokens());
    }

    @Test
    @DisplayName("OpenAI 兼容协议 → yml 里配的 body 优先于默认值")
    void openAiUsesConfiguredBody() {
        OpenAiChatOptions options = OpenAiChatOptions.builder().model("qwen3.5-omni-flash").build();

        ChatOptions result = WebSearchSupport.apply(options,
                openAiProvider(true, Map.of("enable_search", true, "search_options", Map.of("forced_search", true))),
                true, "bailian", "qwen3.5-omni-flash");

        OpenAiChatOptions oai = (OpenAiChatOptions) result;
        assertEquals(Boolean.TRUE, oai.getExtraBody().get("enable_search"));
        assertTrue(oai.getExtraBody().containsKey("search_options"), "自定义的搜索参数也要带上");
    }

    @Test
    @DisplayName("OpenAI 兼容协议 → 原来就有的 extraBody 不能被冲掉")
    void openAiKeepsExistingExtraBody() {
        OpenAiChatOptions options = OpenAiChatOptions.builder()
                .model("qwen3.5-omni-flash")
                .extraBody(Map.of("x-trace-id", "abc"))
                .build();

        ChatOptions result = WebSearchSupport.apply(options, openAiProvider(true, null), true,
                "bailian", "qwen3.5-omni-flash");

        OpenAiChatOptions oai = (OpenAiChatOptions) result;
        assertEquals("abc", oai.getExtraBody().get("x-trace-id"), "已有的扩展字段不能丢");
        assertEquals(Boolean.TRUE, oai.getExtraBody().get("enable_search"));
    }

    @Test
    @DisplayName("Anthropic 协议 → 挂上原生的 web search 工具")
    void anthropicGetsWebSearchTool() {
        AnthropicChatOptions options = AnthropicChatOptions.builder()
                .model("MiniMax-M3")
                .maxTokens(32768)
                .build();

        ChatOptions result = WebSearchSupport.apply(options, anthropicProvider(true, 3), true,
                "minimax", "MiniMax-M3");

        AnthropicChatOptions ant = (AnthropicChatOptions) result;
        assertTrue(ant.getWebSearchTool() != null, "应该挂上 web search 工具");
        assertEquals(3L, ant.getWebSearchTool().getMaxUses());
        assertEquals(32768, ant.getMaxTokens(), "开搜索不能把 max_tokens 弄丢");
    }

    @Test
    @DisplayName("Anthropic 协议 → 没配 maxUses 就不限制次数")
    void anthropicWithoutMaxUses() {
        AnthropicChatOptions options = AnthropicChatOptions.builder().model("MiniMax-M3").build();

        ChatOptions result = WebSearchSupport.apply(options, anthropicProvider(true, null), true,
                "minimax", "MiniMax-M3");

        AnthropicChatOptions ant = (AnthropicChatOptions) result;
        assertTrue(ant.getWebSearchTool() != null);
        assertNull(ant.getWebSearchTool().getMaxUses());
    }

    // ────────────────────────── 入参 VO 的默认值 ──────────────────────────

    @Test
    @DisplayName("前端不传 networkSearch / temperature → 用默认值(false / 0.7)")
    void voDefaults() {
        // Jackson 反序列化走的就是这个无参构造 + setter
        AiChatReqVO vo = new AiChatReqVO();
        vo.setMessage("你好");

        assertFalse(vo.networkSearchEnabled(), "默认不联网搜索");
        assertEquals(0.7, vo.temperatureOrDefault());
    }

    @Test
    @DisplayName("前端显式传 null → 也不能炸,还是走默认值")
    void voNullsAreSafe() {
        AiChatReqVO vo = new AiChatReqVO();
        vo.setMessage("你好");
        vo.setNetworkSearch(null);
        vo.setTemperature(null);

        assertFalse(vo.networkSearchEnabled());
        assertEquals(0.7, vo.temperatureOrDefault());
    }

    @Test
    @DisplayName("builder 建的 VO 也带默认值(别让 @Builder 把初始值吃掉)")
    void voBuilderDefaults() {
        AiChatReqVO vo = AiChatReqVO.builder().message("你好").build();

        assertFalse(vo.networkSearchEnabled());
        assertEquals(0.7, vo.temperatureOrDefault());
    }
}
