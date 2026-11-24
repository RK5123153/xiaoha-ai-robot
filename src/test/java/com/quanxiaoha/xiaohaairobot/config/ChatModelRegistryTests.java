package com.quanxiaoha.xiaohaairobot.config;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.web.server.ResponseStatusException;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * {@link ChatModelRegistry} 的单元测试 —— 不起 Spring 上下文,不联网(只 new 对象)。
 *
 * <p>重点验两件事:yml 里登记过的模型是<b>同一个实例</b>(别每次请求都重建);
 * 动态构建(passthrough)的模型<b>有上限</b> —— 每个 ChatModel 都带一套自己的 HTTP 客户端,
 * 模型名又是调用方给的,不设上限的话乱传模型名就能把连接池和线程池撑爆。
 */
class ChatModelRegistryTests {

    private static ModelCatalogProperties catalog() {
        ModelCatalogProperties props = new ModelCatalogProperties();
        props.setDefaultProvider("minimax");
        ModelCatalogProperties.ProviderConfig minimax = new ModelCatalogProperties.ProviderConfig();
        minimax.setType("anthropic");
        minimax.setApiKey("sk-test");
        minimax.setBaseUrl("https://example.invalid/anthropic");
        minimax.setDefaultModel("MiniMax-M3");
        minimax.getAliases().put("m3", "MiniMax-M3");
        props.getModels().put("minimax", minimax);
        return props;
    }

    @Test
    @DisplayName("yml 里登记过的模型 → 每次取到的是同一个实例")
    void registeredModelIsReused() {
        ChatModelRegistry registry = new ChatModelRegistry(catalog());

        ChatModel first = registry.get("minimax", "MiniMax-M3");
        ChatModel second = registry.getOrBuild("minimax", "MiniMax-M3");

        assertNotNull(first);
        assertSame(first, second, "已登记的模型不该被重新构建(重建 = 新一套 HTTP 客户端)");
    }

    @Test
    @DisplayName("动态构建的模型 → 也只建一次,之后复用")
    void dynamicModelIsCached() {
        ChatModelRegistry registry = new ChatModelRegistry(catalog());

        ChatModel first = registry.getOrBuild("minimax", "some-new-model");
        ChatModel second = registry.getOrBuild("minimax", "some-new-model");

        assertNotNull(first);
        assertSame(first, second);
    }

    @Test
    @DisplayName("动态构建的模型数有上限 —— 超了报 429,而不是无限建 HTTP 客户端")
    void dynamicModelCountIsCapped() {
        ChatModelRegistry registry = new ChatModelRegistry(catalog());

        // 把额度用光
        for (int i = 0; i < ChatModelRegistry.MAX_DYNAMIC_MODELS; i++) {
            assertNotNull(registry.getOrBuild("minimax", "trial-model-" + i));
        }

        ResponseStatusException e = assertThrows(ResponseStatusException.class,
                () -> registry.getOrBuild("minimax", "one-too-many"));

        assertEquals(429, e.getStatusCode().value());
        assertTrue(e.getReason().contains("上限"), "报错要说清是上限:" + e.getReason());
    }

    @Test
    @DisplayName("上限是按 provider 分别算的")
    void capIsPerProvider() {
        ModelCatalogProperties props = catalog();
        ModelCatalogProperties.ProviderConfig deepseek = new ModelCatalogProperties.ProviderConfig();
        deepseek.setType("openai");
        deepseek.setApiKey("sk-test");
        deepseek.setBaseUrl("https://example.invalid/v1");
        deepseek.setDefaultModel("deepseek-chat");
        props.getModels().put("deepseek", deepseek);

        ChatModelRegistry registry = new ChatModelRegistry(props);

        for (int i = 0; i < ChatModelRegistry.MAX_DYNAMIC_MODELS; i++) {
            registry.getOrBuild("minimax", "trial-" + i);
        }
        // minimax 的额度用光了,deepseek 还能继续
        assertNotNull(registry.getOrBuild("deepseek", "another-trial"));
    }
}
