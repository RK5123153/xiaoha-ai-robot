package com.quanxiaoha.xiaohaairobot.config;

import com.quanxiaoha.xiaohaairobot.config.ChatModelRouter.Resolved;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.web.server.ResponseStatusException;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * {@link MultimodalModelResolver} 的单元测试 —— 不起 Spring 上下文,不连 Cassandra,不烧 token。
 * <p>覆盖:默认模型缺 key 时兜底 vs 显式点名不兜底,以及报错文案是否说清缺什么。
 */
class MultimodalModelResolverTests {

    /**
     * @param withKey 哪些 provider 配了 key
     */
    private static ModelCatalogProperties catalog(String... withKey) {
        ModelCatalogProperties props = new ModelCatalogProperties();

        ModelCatalogProperties.ProviderConfig minimax = new ModelCatalogProperties.ProviderConfig();
        minimax.setType("anthropic");
        minimax.setApiKey(List.of(withKey).contains("minimax") ? "sk-test" : "");
        minimax.setDefaultModel("MiniMax-M3");
        props.getModels().put("minimax", minimax);

        ModelCatalogProperties.ProviderConfig bailian = new ModelCatalogProperties.ProviderConfig();
        bailian.setType("openai");
        bailian.setApiKey(List.of(withKey).contains("bailian") ? "sk-test" : "");
        bailian.setDefaultModel("qwen3.5-omni-flash");
        props.getModels().put("bailian", bailian);

        return props;
    }

    /** 多模态配置:默认模型 + 白名单 */
    private static MultimodalProperties multimodal(String defaultModel, String... visionProviders) {
        MultimodalProperties props = new MultimodalProperties();
        props.setDefaultModel(defaultModel);
        props.setVisionProviders(List.of(visionProviders));
        return props;
    }

    private static MultimodalModelResolver resolver(ModelCatalogProperties catalog, MultimodalProperties multimodal) {
        // ChatModelRegistry 只 new ChatModel 对象,不联网,传个假 key 就行
        ChatModelRegistry registry = new ChatModelRegistry(catalog);
        // 数据库模型清单(t_ai_model)这里给个「永远查不到」的桩 —— 本测试只关心多模态路由,不该连数据库
        // 数据库模型清单(t_ai_model)这里给个「永远是空的」桩 —— 本测试只关心多模态路由,不该连数据库
        ChatModelRouter router = new ChatModelRouter(catalog, registry, () -> List.of());
        return new MultimodalModelResolver(router, catalog, multimodal);
    }

    @Test
    @DisplayName("默认模型所在的 provider 有 key → 就用它")
    void defaultModelWithKey() {
        MultimodalModelResolver resolver = resolver(catalog("minimax"),
                multimodal("minimax", "bailian", "minimax"));

        Resolved r = resolver.resolve(null);
        assertEquals("minimax", r.provider());
        assertEquals("MiniMax-M3", r.model());
    }

    @Test
    @DisplayName("默认模型没 key → 自动兜底到白名单里另一个配好 key 的 provider")
    void defaultModelFallsBack() {
        // 默认用 bailian(没 key),白名单里 minimax 有 key
        MultimodalModelResolver resolver = resolver(catalog("minimax"),
                multimodal("bailian", "bailian", "minimax"));

        Resolved r = resolver.resolve(null);
        assertEquals("minimax", r.provider());
        assertEquals("MiniMax-M3", r.model());
    }

    @Test
    @DisplayName("显式指定的模型没 key → 明确报错,不偷偷换")
    void explicitModelDoesNotFallBack() {
        MultimodalModelResolver resolver = resolver(catalog("minimax"),
                multimodal("minimax", "bailian", "minimax"));

        ResponseStatusException e = assertThrows(ResponseStatusException.class,
                () -> resolver.resolve("bailian"));
        assertEquals(503, e.getStatusCode().value());
        assertTrue(e.getReason().contains("bailian"), "报错应点名 provider:" + e.getReason());
        assertTrue(e.getReason().contains("API key"), "报错应说明缺的是 API key:" + e.getReason());
    }

    @Test
    @DisplayName("白名单里一个配好 key 的都没有 → 503(没人能兜底)")
    void noUsableProvider() {
        MultimodalModelResolver resolver = resolver(catalog(),
                multimodal("bailian", "bailian", "minimax"));

        ResponseStatusException e = assertThrows(ResponseStatusException.class,
                () -> resolver.resolve(null));
        assertEquals(503, e.getStatusCode().value());
    }

    @Test
    @DisplayName("provider 不在多模态白名单里 → 400(它不支持图片输入)")
    void providerNotInWhitelist() {
        // minimax 有 key,但白名单里只有 bailian
        MultimodalModelResolver resolver = resolver(catalog("minimax"),
                multimodal("minimax", "bailian"));

        ResponseStatusException e = assertThrows(ResponseStatusException.class,
                () -> resolver.resolve(null));
        assertEquals(400, e.getStatusCode().value());
        assertTrue(e.getReason().contains("白名单"), "报错应说明是白名单问题:" + e.getReason());
    }

    @Test
    @DisplayName("默认模型压根没配 → 503,提示去配 app.multimodal.default-model")
    void defaultModelMissing() {
        MultimodalModelResolver resolver = resolver(catalog("minimax"),
                multimodal(null, "minimax"));

        ResponseStatusException e = assertThrows(ResponseStatusException.class,
                () -> resolver.resolve(null));
        assertEquals(503, e.getStatusCode().value());
        assertTrue(e.getReason().contains("app.multimodal.default-model"), "报错应点名配置项:" + e.getReason());
    }
}
