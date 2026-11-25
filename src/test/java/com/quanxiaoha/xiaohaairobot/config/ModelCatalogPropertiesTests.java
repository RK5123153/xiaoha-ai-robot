package com.quanxiaoha.xiaohaairobot.config;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * {@link ModelCatalogProperties} 的单元测试 —— 重点是「某个 provider 现在连不连得上」。
 *
 * <p>这个判断决定前端模型选择器里出现哪些模型:列出一个连不上的模型,
 * 用户挑了才发现调不通,白跑一趟还像出了 bug。
 */
class ModelCatalogPropertiesTests {

    /** 造一个带 api-key 的 provider */
    private static ModelCatalogProperties.ProviderConfig provider(String apiKey) {
        ModelCatalogProperties.ProviderConfig cfg = new ModelCatalogProperties.ProviderConfig();
        cfg.setApiKey(apiKey);
        cfg.setDefaultModel("some-model");
        return cfg;
    }

    @Test
    @DisplayName("配了 key 的 provider → 现在能用")
    void providerWithKeyIsReady() {
        ModelCatalogProperties catalog = new ModelCatalogProperties();
        catalog.getModels().put("minimax", provider("sk-xxx"));

        assertTrue(catalog.isProviderReady("minimax"));
    }

    @Test
    @DisplayName("没配 key / key 是空串 → 现在用不了(列进选择器就是坑用户)")
    void providerWithoutKeyIsNotReady() {
        ModelCatalogProperties catalog = new ModelCatalogProperties();
        catalog.getModels().put("deepseek", provider(""));
        catalog.getModels().put("empty", provider(null));

        assertFalse(catalog.isProviderReady("deepseek"));
        assertFalse(catalog.isProviderReady("empty"));
    }

    @Test
    @DisplayName("压根没配这个 provider → 用不了")
    void unknownProviderIsNotReady() {
        ModelCatalogProperties catalog = new ModelCatalogProperties();

        assertFalse(catalog.isProviderReady("deepseek"));
        assertFalse(catalog.isProviderReady(null));
        assertFalse(catalog.isProviderReady("  "));
    }
}
