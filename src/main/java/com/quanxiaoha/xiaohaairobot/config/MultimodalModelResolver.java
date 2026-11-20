package com.quanxiaoha.xiaohaairobot.config;

import com.quanxiaoha.xiaohaairobot.config.ChatModelRouter.Resolved;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;
import org.springframework.web.server.ResponseStatusException;

import java.util.List;

/**
 * 多模态模型解析 —— 决定「这次看图用哪个模型」。
 *
 * <p>从 {@code MultimodalController} 里抽出来,是因为这段规则有分支、有兜底、有报错文案,
 * 而控制器很难做单元测试(它依赖 Spring 上下文 + Cassandra)。
 * 抽成组件后就能不起服务、不连数据库地测这几条规则。
 *
 * <p><b>三条规则</b>:
 * <ol>
 *   <li>provider 必须配了 API key —— 否则厂商直接 401,前端看不出是没配 key</li>
 *   <li>provider 必须在多模态白名单({@code app.multimodal.vision-providers})里
 *       —— 否则纯文本模型收到图片会报错</li>
 *   <li>模型 ID 必须在 {@code app.models} 里能查到 —— 否则路由直接抛异常</li>
 * </ol>
 *
 * <p>⚠️ <b>兜底规则:显式指定的模型不兜底,默认模型才兜底</b>。
 * 用户点名要某个模型({@code ?model=xxx})却因为没 key 用不了,
 * 那是「你点的菜没这家店」,得明确报错让人去配 key;
 * 而<b>默认</b>模型因为某个 provider 少配了一个 key 就让整个「看图说话」瘫掉,
 * 是很冤的 —— 白名单里往往还有另一个能用的,自动切过去更好。
 */
@Component
public class MultimodalModelResolver {

    private static final Logger log = LoggerFactory.getLogger(MultimodalModelResolver.class);

    /** 模型路由:把 {@code ?model=} 解析成 (provider, 模型 ID) */
    private final ChatModelRouter router;

    /** 所有 provider 的配置(查 api-key / default-model) */
    private final ModelCatalogProperties catalog;

    /** 多模态的配置(默认模型 + 白名单) */
    private final MultimodalProperties multimodal;

    public MultimodalModelResolver(ChatModelRouter router, ModelCatalogProperties catalog,
                                   MultimodalProperties multimodal) {
        this.router = router;
        this.catalog = catalog;
        this.multimodal = multimodal;
    }

    /**
     * 解析并校验本次请求该用哪个多模态模型。
     *
     * @param model 调用方指定的模型(空 = 用 {@code app.multimodal.default-model})
     * @return (provider, 模型 ID)
     * @throws ResponseStatusException 参数/配置有问题(400 / 503)
     */
    public Resolved resolve(String model) {
        boolean explicit = model != null && !model.isBlank();
        String input = explicit ? model : multimodal.getDefaultModel();
        if (input == null || input.isBlank()) {
            throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE,
                    "多模态模型没配置:请设置 app.multimodal.default-model"
                            + "(别名 / provider 名 / 完整模型 ID 都行),或用 ?model= 指定");
        }
        Resolved r = router.resolve(input);

        ModelCatalogProperties.ProviderConfig cfg = catalog.getModels().get(r.provider());
        if (cfg == null) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST,
                    "provider '" + r.provider() + "' 在 app.models 里没有配置");
        }
        if (!hasApiKey(cfg)) {
            if (explicit) {
                // 用户点名要它 —— 不偷偷换,直接说清楚缺什么
                throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, String.format(
                        "provider '%s' 没有配置 API key(app.models.%s.api-key),厂商会直接拒绝(401)。"
                                + "请设置对应的环境变量后重试;或者用 ?model= 换一个已配好 key 的多模态模型"
                                + "(支持图片的 provider:%s)",
                        r.provider(), r.provider(), multimodal.getVisionProviders()));
            }
            // 默认模型 —— 自动换一个能用的,别让整个功能瘫掉
            Resolved fallback = fallbackVisionModel();
            if (fallback == null) {
                throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, String.format(
                        "provider '%s' 没有配置 API key(app.models.%s.api-key),厂商会直接拒绝(401)。"
                                + "请设置对应的环境变量后重试;或者用 ?model= 换一个已配好 key 的多模态模型"
                                + "(支持图片的 provider:%s)",
                        r.provider(), r.provider(), multimodal.getVisionProviders()));
            }
            log.warn("[v9] 默认多模态模型 '{}' 用的 provider '{}' 没配 API key,自动改用 '{}({})'。"
                            + "想固定用哪个就改 app.multimodal.default-model",
                    input, r.provider(), fallback.provider(), fallback.model());
            r = fallback;
        }
        List<String> vision = multimodal.getVisionProviders();
        if (vision != null && !vision.isEmpty() && !vision.contains(r.provider())) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, String.format(
                    "provider '%s'(模型 %s)不在多模态白名单里 —— 它不支持图片输入。"
                            + "支持图片的 provider:%s",
                    r.provider(), r.model(), vision));
        }
        return r;
    }

    /** provider 有没有配 API key(配了空串等于没配 —— 那会让厂商直接 401) */
    private static boolean hasApiKey(ModelCatalogProperties.ProviderConfig cfg) {
        return cfg.getApiKey() != null && !cfg.getApiKey().isBlank();
    }

    /**
     * 在多模态白名单里找一个「配了 key」的 provider 兜底。
     *
     * <p>用它的 default-model —— 白名单的语义就是「这个 provider 的模型支持图片输入」,
     * 所以它的默认模型也应该是能看图的那个。
     *
     * @return 兜底的模型;白名单里一个能用的都没有时返回 null
     */
    private Resolved fallbackVisionModel() {
        List<String> vision = multimodal.getVisionProviders();
        if (vision == null || vision.isEmpty()) {
            return null;
        }
        for (String provider : vision) {
            ModelCatalogProperties.ProviderConfig cfg = catalog.getModels().get(provider);
            if (cfg == null || !hasApiKey(cfg)) {
                continue;
            }
            String model = cfg.getDefaultModel();
            if (model == null || model.isBlank()) {
                continue;
            }
            return new Resolved(provider, model);
        }
        return null;
    }
}
