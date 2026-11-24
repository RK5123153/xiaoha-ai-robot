package com.quanxiaoha.xiaohaairobot.config;

import com.quanxiaoha.xiaohaairobot.config.ChatModelRouter.Resolved;
import com.quanxiaoha.xiaohaairobot.domain.dos.AiModelDO;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * {@link ChatModelRouter} 的单元测试 —— 不起 Spring 上下文,不连数据库,不烧 token。
 *
 * <p>覆盖:模型清单里的 code / 展示名都能路由到正确的 provider;
 * yml 里的 alias 优先级高于清单;清单里 provider 没配的当没命中。
 */
class ChatModelRouterTests {

    /** 一个 minimax provider(带别名) */
    private static ModelCatalogProperties.ProviderConfig minimax() {
        ModelCatalogProperties.ProviderConfig cfg = new ModelCatalogProperties.ProviderConfig();
        cfg.setType("anthropic");
        cfg.setApiKey("sk-test");
        cfg.setDefaultModel("MiniMax-M3");
        cfg.getAliases().put("m3", "MiniMax-M3");
        return cfg;
    }

    /** 一个 deepseek provider */
    private static ModelCatalogProperties.ProviderConfig deepseek() {
        ModelCatalogProperties.ProviderConfig cfg = new ModelCatalogProperties.ProviderConfig();
        cfg.setType("openai");
        cfg.setApiKey("sk-test");
        cfg.setDefaultModel("deepseek-chat");
        cfg.getAliases().put("ds", "deepseek-chat");
        return cfg;
    }

    /** 模型清单里的一行:code=deepseek-chat(真要调的),name=DeepSeek-V3(给用户看的) */
    private static AiModelDO catalogRow(String code, String name, String provider) {
        return AiModelDO.builder()
                .code(code).name(name).provider(provider)
                .webSearch(true).enabled(true).sortNo(1)
                .build();
    }

    private static ChatModelRouter router(ModelCatalogProperties catalog, List<AiModelDO> rows) {
        return new ChatModelRouter(catalog, new ChatModelRegistry(catalog), () -> rows);
    }

    private static ModelCatalogProperties catalog() {
        ModelCatalogProperties props = new ModelCatalogProperties();
        props.setDefaultProvider("minimax");
        props.getModels().put("minimax", minimax());
        props.getModels().put("deepseek", deepseek());
        return props;
    }

    @Test
    @DisplayName("模型清单里的 code → 路由到清单指定的 provider")
    void codeMatchesCatalog() {
        ChatModelRouter router = router(catalog(),
                List.of(catalogRow("deepseek-chat", "DeepSeek-V3", "deepseek")));

        Resolved r = router.resolve("deepseek-chat");

        assertEquals("deepseek", r.provider());
        assertEquals("deepseek-chat", r.model());
    }

    @Test
    @DisplayName("模型清单里的「展示名」也要认 → 不能兜底到默认 provider")
    void displayNameMatchesCatalog() {
        // 用户照着界面手输展示名「DeepSeek-V3」,而不是 code「deepseek-chat」
        ChatModelRouter router = router(catalog(),
                List.of(catalogRow("deepseek-chat", "DeepSeek-V3", "deepseek")));

        Resolved r = router.resolve("DeepSeek-V3");

        assertEquals("deepseek", r.provider(), "展示名应该路由到清单指定的 provider,而不是默认 provider");
        assertEquals("deepseek-chat", r.model(), "真正要调的仍然是 code");
    }

    @Test
    @DisplayName("展示名大小写不敏感(前端展示「DeepSeek-V3」,用户可能敲「deepseek-v3」)")
    void displayNameIsCaseInsensitive() {
        ChatModelRouter router = router(catalog(),
                List.of(catalogRow("deepseek-chat", "DeepSeek-V3", "deepseek")));

        Resolved r = router.resolve("deepseek-v3");

        assertEquals("deepseek", r.provider());
        assertEquals("deepseek-chat", r.model());
    }

    @Test
    @DisplayName("yml 里的 alias 优先级高于模型清单 —— 别让数据库改个名就把老调用打翻")
    void aliasWinsOverCatalog() {
        // 清单里有一行 code=deepseek-chat;但 yml 里 m3 指向 minimax 的 MiniMax-M3
        ChatModelRouter router = router(catalog(),
                List.of(catalogRow("m3", "别名撞车", "deepseek")));

        Resolved r = router.resolve("m3");

        assertEquals("minimax", r.provider());
        assertEquals("MiniMax-M3", r.model());
    }

    @Test
    @DisplayName("清单里的 provider 没配(连接参数不在 yml 里)→ 当没命中,继续兜底")
    void catalogRowWithUnknownProviderFallsThrough() {
        ChatModelRouter router = router(catalog(),
                List.of(catalogRow("some-model", "某模型", "not-configured")));

        Resolved r = router.resolve("some-model");

        assertEquals("minimax", r.provider(), "provider 没配的清单行调不起来,应该兜底");
        assertEquals("some-model", r.model(), "原样透传给默认 provider");
    }

    @Test
    @DisplayName("什么都不认 → 兜底到默认 provider,原样透传(临时试新模型 ID 用)")
    void unknownFallsThroughToDefaultProvider() {
        ChatModelRouter router = router(catalog(), List.of());

        Resolved r = router.resolve("gpt-4o");

        assertEquals("minimax", r.provider());
        assertEquals("gpt-4o", r.model());
    }

    @Test
    @DisplayName("「provider 名 - 别名」→ 该 alias 指向的真实模型 ID")
    void providerPrefixedAlias() {
        // 「minimax-m3」不该靠厂商宽容才调得动 —— minimax 的 m3 就是 MiniMax-M3
        ChatModelRouter router = router(catalog(), List.of());

        Resolved r = router.resolve("minimax-m3");

        assertEquals("minimax", r.provider());
        assertEquals("MiniMax-M3", r.model());
    }

    @Test
    @DisplayName("「provider 名 - 别名」大小写不敏感")
    void providerPrefixedAliasIsCaseInsensitive() {
        ChatModelRouter router = router(catalog(), List.of());

        Resolved r = router.resolve("MiniMax-M3");

        assertEquals("minimax", r.provider());
        assertEquals("MiniMax-M3", r.model());
    }

    @Test
    @DisplayName("后缀不是已知 alias(如 minimax-m4)→ 不认,留给兜底透传")
    void providerPrefixedUnknownAliasFallsThrough() {
        ChatModelRouter router = router(catalog(), List.of());

        Resolved r = router.resolve("minimax-m4");

        assertEquals("minimax", r.provider());
        assertEquals("minimax-m4", r.model(), "没配过的别名不该被当成已知模型");
    }

    @Test
    @DisplayName("模型清单里的 code 优先于「provider 名 - 别名」")
    void catalogCodeWinsOverPrefixedAlias() {
        // 清单里真有一个 code=minimax-m3 的模型 → 那是厂商认的 ID,优先
        ChatModelRouter router = router(catalog(),
                List.of(catalogRow("minimax-m3", "某个模型", "deepseek")));

        Resolved r = router.resolve("minimax-m3");

        assertEquals("deepseek", r.provider());
        assertEquals("minimax-m3", r.model());
    }

    @Test
    @DisplayName("可用模型清单 → 报错时列给用户看")
    void availableModels() {
        ChatModelRouter router = router(catalog(),
                List.of(catalogRow("deepseek-chat", "DeepSeek-V3", "deepseek")));

        List<String> minimaxModels = router.availableModels("minimax");
        assertTrue(minimaxModels.contains("MiniMax-M3"), "该 provider 的默认模型应该在:" + minimaxModels);

        List<String> deepseekModels = router.availableModels("deepseek");
        assertTrue(deepseekModels.contains("deepseek-chat"), "清单里的 code 也应该在:" + deepseekModels);

        assertTrue(router.availableModels("not-exist").isEmpty(), "没配的 provider 没有可用模型");
    }
}
