package com.quanxiaoha.xiaohaairobot.config;

import com.quanxiaoha.xiaohaairobot.config.ModelCatalogProperties.ProviderConfig;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;
import org.springframework.web.server.ResponseStatusException;

import java.util.Map;

/**
 * 把 {@code ?model=xxx} 解析成「用哪个 provider 的哪个模型」。
 *
 * <p>解析规则(4 条,按顺序试):
 * <ol>
 *   <li>不传或空       → {@code app.default-provider} 的 default-model</li>
 *   <li>是 provider 名 → 该 provider 的 default-model</li>
 *   <li>是某 provider 的 alias → 该 provider 的实际模型 ID</li>
 *   <li>都不是         → 走 default-provider,把输入原样当 model ID 兜底(动态 build ChatModel)</li>
 * </ol>
 *
 * <p>抽出来是因为 {@code /ai/**} 和 {@code /v3/ai/**} 两条路径都要按同一套规则路由模型,
 * 复制两份的话改路由规则一定会漏改一处。
 */
@Component
public class ChatModelRouter {

    /** 模型目录配置(app.models.*) */
    private final ModelCatalogProperties catalog;

    /** ChatModel 工厂 */
    private final ChatModelRegistry registry;

    public ChatModelRouter(ModelCatalogProperties catalog, ChatModelRegistry registry) {
        this.catalog = catalog;
        this.registry = registry;
    }

    /** 解析结果:用到的 provider 和最终落到 API 的实际模型 ID */
    public record Resolved(String provider, String model) {
    }

    /**
     * 把 {@code ?model=} 的输入解析成 (provider, model ID)。
     *
     * @param input 用户传的模型标识;null / 空串走默认 provider
     */
    public Resolved resolve(String input) {
        if (input == null || input.isBlank()) {
            return resolveDefault();
        }

        String probe = input.toLowerCase();

        // (2) 命中 provider 名
        ProviderConfig byName = catalog.getModels().get(probe);
        if (byName != null) {
            return new Resolved(probe, byName.getDefaultModel());
        }

        // (3) 命中任意 provider 的 alias
        for (Map.Entry<String, ProviderConfig> e : catalog.getModels().entrySet()) {
            Map<String, String> aliases = e.getValue().getAliases();
            if (aliases == null) {
                continue;
            }
            String actual = lookupAlias(aliases, probe);
            if (actual != null) {
                return new Resolved(e.getKey(), actual);
            }
        }

        // (4) 兜底:走 default-provider,原输入原样作为 model ID 透传
        Resolved fb = resolveDefault();
        return new Resolved(fb.provider(), input);
    }

    /**
     * 在别名表里查一个别名 —— <b>大小写不敏感</b>。
     *
     * <p>⚠️ 别名表在 yml 里是用户手写的,可能写成 {@code M3} / {@code H3-Image};
     * 而调用方传的 {@code ?model=} 我们统一转小写。
     * 如果只转输入不转表,yml 里写大写的别名就永远匹配不上
     * (而 {@code ModelCatalogProperties} 的注释明确写着「key 不区分大小写」)。
     *
     * @param aliases 别名表
     * @param probe   已转小写的查找键
     * @return 命中的真实模型 ID;没命中返回 null
     */
    private static String lookupAlias(Map<String, String> aliases, String probe) {
        String actual = aliases.get(probe);
        if (actual != null) {
            return actual;
        }
        for (Map.Entry<String, String> e : aliases.entrySet()) {
            if (e.getKey() != null && e.getKey().equalsIgnoreCase(probe)) {
                return e.getValue();
            }
        }
        return null;
    }

    /** 默认路由:app.default-provider 的 default-model */
    public Resolved resolveDefault() {
        String dp = catalog.getDefaultProvider();
        if (dp == null) {
            throw new IllegalStateException(
                    "app.default-provider 未配置,且 ?model 也未传入,无法路由");
        }
        ProviderConfig cfg = catalog.getModels().get(dp);
        if (cfg == null) {
            throw new IllegalStateException(
                    "app.default-provider='" + dp + "' 在 app.models 里找不到对应配置");
        }
        return new Resolved(dp, cfg.getDefaultModel());
    }

    /**
     * 按 (provider, model) 取 ChatModel。
     *
     * <p>取不到会按 provider 的配置动态 build 一个(见 {@link ChatModelRegistry#getOrBuild}),
     * 这样「yml 里没预注册的模型 ID」也能临时试。
     */
    public ChatModel chatModelOf(String providerName, String modelId) {
        // ⚠️ 先检查 API key 有没有配:没配就直接调模型,厂商那边会返回
        // 401 / 「api key is required」之类的原始错误,前端只能看到一个笼统的 500,
        // 根本猜不到是「key 没配」。这里提前拦一道,给一句能照着改的话
        // (和 MultimodalModelResolver 的做法一致)。
        ModelCatalogProperties.ProviderConfig cfg = catalog.getModels().get(providerName);
        if (cfg != null && (cfg.getApiKey() == null || cfg.getApiKey().isBlank())) {
            throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, String.format(
                    "provider '%s' 没有配置 API key(app.models.%s.api-key),厂商会直接拒绝。"
                            + "请设置对应的环境变量后重试;或者用 ?model= 换一个已配好 key 的模型",
                    providerName, providerName));
        }
        ChatModel cm = registry.getOrBuild(providerName, modelId);
        if (cm == null) {
            throw new IllegalStateException(
                    "provider '" + providerName + "' 在 app.models 里找不到配置,无法路由到模型 '" + modelId + "'");
        }
        return cm;
    }

    /** 按解析结果取 ChatModel */
    public ChatModel chatModelOf(Resolved resolved) {
        return chatModelOf(resolved.provider(), resolved.model());
    }

    /**
     * 取该 provider 的 Anthropic 思考预算(没有配就是 null)。
     *
     * <p>用于校验「请求里临时改小的 max_tokens」会不会把思考预算挤没 ——
     * max_tokens 是「思考 + 正文」的总预算,两者相等会让模型只吐思考不吐正文。
     */
    public Long thinkingBudgetOf(String providerName) {
        ProviderConfig cfg = catalog.getModels().get(providerName);
        if (cfg == null) {
            return null;
        }
        return cfg.getThinkingBudgetTokens();
    }
}
