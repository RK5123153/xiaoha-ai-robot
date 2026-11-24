package com.quanxiaoha.xiaohaairobot.service;

import com.quanxiaoha.xiaohaairobot.config.ModelCatalogProperties;
import com.quanxiaoha.xiaohaairobot.config.ModelCatalogProperties.ProviderConfig;
import com.quanxiaoha.xiaohaairobot.config.ModelCatalogProperties.WebSearchConfig;
import com.quanxiaoha.xiaohaairobot.support.PromptOptionsSupport;
import com.quanxiaoha.xiaohaairobot.support.WebSearchSupport;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.ai.anthropic.AnthropicChatOptions;
import org.springframework.ai.chat.client.ChatClient;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.model.Generation;
import org.springframework.ai.chat.prompt.ChatOptions;
import org.springframework.ai.chat.prompt.Prompt;
import reactor.core.publisher.Flux;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 流式对话接口({@code /chat/completion})的「选项装配」测试 —— 不起 Spring 上下文,不连数据库,不烧 token。
 *
 * <p>验的是最隐蔽的一环:<b>ChatClient 会把「模型默认选项」和「本次请求的选项」再合并一次</b>
 * ({@code DefaultChatClientUtils} 里 {@code model.getOptions().mutate().combineWith(请求选项)}),
 * 合并时只搬运非 null 的字段 —— 联网搜索开关、温度这些「本次请求才定」的值,
 * 只要在这一步被丢掉,请求就会悄悄变成「没联网、温度还是默认值」,而且不报错。
 */
class ChatCompletionOptionTests {

    /** 只记录 Prompt 的假模型 —— 不联网,但能拿到最终发给模型的 Prompt */
    private static class RecordingChatModel implements ChatModel {

        private final ChatOptions options;

        /** 最终发给模型的 Prompt */
        Prompt captured;

        RecordingChatModel(ChatOptions options) {
            this.options = options;
        }

        @Override
        public ChatOptions getOptions() {
            return options;
        }

        @Override
        public ChatResponse call(Prompt prompt) {
            this.captured = prompt;
            return new ChatResponse(List.of(new Generation(new AssistantMessage("ok"))));
        }

        @Override
        public Flux<ChatResponse> stream(Prompt prompt) {
            this.captured = prompt;
            return Flux.empty();
        }
    }

    /** 一个开了联网搜索的 Anthropic 协议 provider */
    private static ProviderConfig minimaxWithWebSearch() {
        ProviderConfig cfg = new ProviderConfig();
        cfg.setType("anthropic");
        cfg.setDefaultModel("MiniMax-M3");
        WebSearchConfig ws = new WebSearchConfig();
        ws.setEnabled(true);
        ws.setMaxUses(3);
        cfg.setWebSearch(ws);
        return cfg;
    }

    @Test
    @DisplayName("ChatClient 合并选项后,联网搜索开关 / 温度 / max_tokens 都得活到最终请求上")
    void optionsSurviveChatClientMerge() {
        // 模型默认选项 —— 和 ChatModelRegistry 建出来的 AnthropicChatModel 一样
        AnthropicChatOptions defaults = AnthropicChatOptions.builder()
                .model("MiniMax-M3")
                .maxTokens(32768)
                .temperature(0.8)
                .build();
        RecordingChatModel model = new RecordingChatModel(defaults);

        // ── 复刻 ChatCompletionService 的选项装配三步 ──
        // 1) 本次请求的温度盖掉模型默认值
        ChatOptions options = PromptOptionsSupport.merge(model, 4096L, 0.7, null);
        // 2) 挂上联网搜索开关
        options = WebSearchSupport.apply(options, minimaxWithWebSearch(), true, "minimax", "MiniMax-M3");
        // 3) ChatClient 要的是构造器而不是构造好的选项
        ChatOptions.Builder<?> builder = options.mutate();

        ChatClient client = ChatClient.builder(model).defaultSystem("系统提示词").build();
        client.prompt().options(builder).user("你好").stream().chatResponse().blockLast();

        assertNotNull(model.captured, "应该真的调了一次模型");
        AnthropicChatOptions sent = (AnthropicChatOptions) model.captured.getOptions();
        assertNotNull(sent.getWebSearchTool(), "联网搜索开关在 ChatClient 合并后被弄丢了");
        assertEquals(3L, sent.getWebSearchTool().getMaxUses());
        assertEquals(0.7, sent.getTemperature(), "本次请求的温度被模型默认值盖回去了");
        assertEquals(32768, sent.getMaxTokens(), "max_tokens 丢了 = 思考链会把额度吃光");
        assertEquals("MiniMax-M3", sent.getModel());
    }

    @Test
    @DisplayName("不开联网搜索 → 最终请求上不该有搜索工具")
    void noWebSearchToolWhenDisabled() {
        AnthropicChatOptions defaults = AnthropicChatOptions.builder()
                .model("MiniMax-M3")
                .maxTokens(32768)
                .build();
        RecordingChatModel model = new RecordingChatModel(defaults);

        ChatOptions options = PromptOptionsSupport.merge(model, 4096L, 0.7, null);
        options = WebSearchSupport.apply(options, minimaxWithWebSearch(), false, "minimax", "MiniMax-M3");

        ChatClient client = ChatClient.builder(model).defaultSystem("系统提示词").build();
        client.prompt().options(options.mutate()).user("你好").stream().chatResponse().blockLast();

        AnthropicChatOptions sent = (AnthropicChatOptions) model.captured.getOptions();
        assertTrue(sent.getWebSearchTool() == null, "没开联网搜索就不该挂搜索工具");
    }

    @Test
    @DisplayName("OpenAI 兼容协议:联网搜索开关也得活到最终请求的 extraBody 上")
    void openAiExtraBodySurvivesMerge() {
        org.springframework.ai.openai.OpenAiChatOptions defaults =
                org.springframework.ai.openai.OpenAiChatOptions.builder()
                        .model("qwen3.5-omni-flash")
                        .maxTokens(4096)
                        .build();
        RecordingChatModel model = new RecordingChatModel(defaults);

        ProviderConfig cfg = new ProviderConfig();
        cfg.setType("openai");
        WebSearchConfig ws = new WebSearchConfig();
        ws.setEnabled(true);
        cfg.setWebSearch(ws);

        ChatOptions options = PromptOptionsSupport.merge(model, null, 0.7, null);
        options = WebSearchSupport.apply(options, cfg, true, "bailian", "qwen3.5-omni-flash");

        ChatClient client = ChatClient.builder(model).defaultSystem("系统提示词").build();
        client.prompt().options(options.mutate()).user("你好").stream().chatResponse().blockLast();

        org.springframework.ai.openai.OpenAiChatOptions sent =
                (org.springframework.ai.openai.OpenAiChatOptions) model.captured.getOptions();
        assertNotNull(sent.getExtraBody(), "联网搜索开关在 ChatClient 合并后被弄丢了");
        assertEquals(Boolean.TRUE, sent.getExtraBody().get("enable_search"));
        assertEquals(4096, sent.getMaxTokens());
    }
}
