package com.quanxiaoha.xiaohaairobot.config;

import com.quanxiaoha.xiaohaairobot.config.ModelCatalogProperties.ProviderConfig;
import com.quanxiaoha.xiaohaairobot.domain.dos.AiModelDO;
import com.quanxiaoha.xiaohaairobot.service.ModelCatalog;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;
import org.springframework.web.server.ResponseStatusException;

import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.function.Function;

/**
 * 把 {@code ?model=xxx} 解析成「用哪个 provider 的哪个模型」,供 {@code /ai/**}、{@code /v3/ai/**}、
 * {@code /chat/completion} 共用同一套规则。
 *
 * <p>规则(按顺序):空 → 默认 provider 的 default-model;是 provider 名 → 该 provider 的 default-model;
 * 是 alias → 该 provider 的真实模型 ID;是数据库模型清单(t_ai_model)里的 <b>code</b> 或 <b>展示名</b>
 * → 该清单指定的 provider + 模型;是「provider 名 - alias」(比如 minimax-m3)→ 该 alias 指向的模型;
 * 都不是 → 走默认 provider 并原样当模型 ID 透传。
 *
 * <p>⚠️ 顺序不能随意调:yml 里的 provider 名和 alias 优先级高于数据库清单 ——
 *    前端模型选择器给的是清单里的 code,但老代码用的一直是别名,别让数据库改个名就把老调用打翻。
 *
 * <p>⚠️ <b>清单里的「展示名」也要认</b>:前端摆给用户看的是 name(比如「DeepSeek-V3」),
 *    真正要调的是 code(比如「deepseek-chat」)。只认 code 的话,用户手输展示名会一路兜底到默认 provider,
 *    最后拿到厂商一句「unknown model 'DeepSeek-V3'」—— 错误发生在错误的厂商身上,极难排查。
 */
@Component
public class ChatModelRouter {

    /** 模型目录配置(app.models.*) */
    private final ModelCatalogProperties catalog;

    /** ChatModel 工厂 */
    private final ChatModelRegistry registry;

    /** 数据库模型清单(t_ai_model)—— 前端模型选择器的数据源 */
    private final ModelCatalog modelCatalog;

    public ChatModelRouter(ModelCatalogProperties catalog, ChatModelRegistry registry,
                           ModelCatalog modelCatalog) {
        this.catalog = catalog;
        this.registry = registry;
        this.modelCatalog = modelCatalog;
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

        // (4) 命中数据库模型清单(t_ai_model)—— 前端模型选择器给的就是它
        //     ⚠️ code 和 name 都要认:前端展示给用户看的是 name(比如「DeepSeek-V3」),
        //     真正要调的是 code(比如「deepseek-chat」)。用户照着界面手输展示名、
        //     或者从别处抄了个模型名,只会给 name —— 只认 code 的话,这种请求会一路兜底到
        //     默认 provider,最后被厂商一句「unknown model」怼回来,排查起来很绕。
        for (Function<AiModelDO, String> field : List.<Function<AiModelDO, String>>of(
                AiModelDO::getCode, AiModelDO::getName)) {
            Optional<Resolved> hit = findInCatalog(input, field).flatMap(this::resolveCatalog);
            if (hit.isPresent()) {
                return hit.get();
            }
        }

        // (5) 「provider 名 - 别名」这种写法(比如「minimax-m3」)
        //     ⚠️ 放在清单之后:模型清单里的 code 是厂商认的真模型 ID,优先认它。
        //     不这么写的话,「minimax-m3」只能靠厂商宽容才调得动 ——
        //     MiniMax 恰好认了,但换个严格的厂商就是一句 unknown model。
        Optional<Resolved> prefixed = resolveProviderPrefixed(input);
        if (prefixed.isPresent()) {
            return prefixed.get();
        }

        // (6) 兜底:走 default-provider,原输入原样作为 model ID 透传
        Resolved fb = resolveDefault();
        return new Resolved(fb.provider(), input);
    }

    /**
     * 解析「provider 名 - 别名」的写法(比如「minimax-m3」→ minimax 的 m3 → MiniMax-M3)。
     *
     * <p>⚠️ 只认「前缀是某个已配置的 provider 名 + 后缀是它的某个 alias」这一种形态;
     * 后缀不是 alias(比如「minimax-m4」这种没配过的)就不认,留给兜底透传 ——
     * 「临时试一个新模型 ID」的路子得留着。
     *
     * @param input 调用方给的模型标识
     * @return 解析结果;不匹配返回 empty
     */
    private Optional<Resolved> resolveProviderPrefixed(String input) {
        int dash = input.indexOf('-');
        if (dash <= 0 || dash == input.length() - 1) {
            return Optional.empty();
        }
        String provider = input.substring(0, dash).toLowerCase(Locale.ROOT);
        ProviderConfig cfg = catalog.getModels().get(provider);
        if (cfg == null || cfg.getAliases() == null) {
            return Optional.empty();
        }
        String actual = lookupAlias(cfg.getAliases(), input.substring(dash + 1).toLowerCase(Locale.ROOT));
        return (actual == null) ? Optional.empty() : Optional.of(new Resolved(provider, actual));
    }

    /**
     * 在模型清单里按某个字段匹配(大小写不敏感)。
     *
     * @param input 调用方给的模型标识
     * @param field 拿哪个字段去比(模型 ID / 展示名)
     */
    private Optional<AiModelDO> findInCatalog(String input, Function<AiModelDO, String> field) {
        if (input == null || input.isBlank()) {
            return Optional.empty();
        }
        String probe = input.strip();
        List<AiModelDO> all = modelCatalog.listEnabled();
        if (all == null || all.isEmpty()) {
            return Optional.empty();
        }
        return all.stream()
                .filter(m -> {
                    String value = field.apply(m);
                    return value != null && value.equalsIgnoreCase(probe);
                })
                .findFirst();
    }

    /**
     * 清单里的一行 → (provider, 模型 ID)。
     *
     * <p>⚠️ 清单里的 provider 必须在 application-models.yml 里有配置(连接参数在那儿),
     * 否则这个模型根本调不起来 —— 当没命中,继续往下走兜底逻辑。
     */
    private Optional<Resolved> resolveCatalog(AiModelDO m) {
        if (m.getProvider() != null && catalog.getModels().containsKey(m.getProvider())) {
            return Optional.of(new Resolved(m.getProvider(), m.getCode()));
        }
        return Optional.empty();
    }

    /**
     * 列出这个 provider 下能用的模型名 —— 报错时列给用户看,省得他自己猜。
     *
     * <p>来源三处:yml 里的 default-model、yml 里的别名指向的真实模型 ID、模型清单里指向该 provider 的 code。
     *
     * @param providerName provider 名
     * @return 模型名清单(去重、保序);provider 没配就是空列表
     */
    public List<String> availableModels(String providerName) {
        ProviderConfig cfg = catalog.getModels().get(providerName);
        if (cfg == null) {
            return List.of();
        }
        LinkedHashSet<String> names = new LinkedHashSet<>();
        if (cfg.getDefaultModel() != null && !cfg.getDefaultModel().isBlank()) {
            names.add(cfg.getDefaultModel());
        }
        if (cfg.getAliases() != null) {
            cfg.getAliases().values().forEach(actual -> {
                if (actual != null && !actual.isBlank()) {
                    names.add(actual);
                }
            });
        }
        List<AiModelDO> all = modelCatalog.listEnabled();
        if (all != null) {
            all.stream()
                    .filter(m -> providerName.equals(m.getProvider()) && m.getCode() != null)
                    .map(AiModelDO::getCode)
                    .forEach(names::add);
        }
        return List.copyOf(names);
    }

    /**
     * 在别名表里查一个别名 —— 大小写不敏感(yml 里是用户手写的,可能写成大写;
     * 而调用方传的 {@code ?model=} 统一转小写)。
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
        // ⚠️ 先检查 API key:没配就直接调模型,厂商会返回 401 之类的原始错误,
        // 前端只看到一个笼统的 500,猜不到是「key 没配」—— 这里提前拦一道。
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
