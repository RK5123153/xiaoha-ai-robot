package com.quanxiaoha.xiaohaairobot.config;

import com.quanxiaoha.xiaohaairobot.config.ModelCatalogProperties.ImageConfig;
import com.quanxiaoha.xiaohaairobot.config.ModelCatalogProperties.ProviderConfig;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.ai.openai.OpenAiImageModel;
import org.springframework.ai.openai.OpenAiImageOptions;
import org.springframework.stereotype.Component;

import java.time.Duration;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 根据 {@code application-models.yml} 中 {@code app.models.<provider>.image.*} 配置,
 * 构造<b>图片生成</b>模型(文生图)。
 *
 * <p><b>为什么不用厂商 SDK</b>:MiniMax 的图片生成接口是 OpenAI 兼容的
 * ({@code POST {base-url}/images/generations},请求体和响应体都是标准 OpenAI 图片格式),
 * 所以直接用 Spring AI 的 {@link OpenAiImageModel} 就行 —— 不用引 dashscope-sdk-java
 * 那种厂商 SDK,少一个依赖、少一层协议转换。
 *
 * <p><b>和 {@link ChatModelRegistry} 的关系</b>:两个平级的注册表,一个管聊天模型、
 * 一个管图片模型。图片模型「不支持图片生成」的 provider 直接不注册
 * (配置里没有 {@code image} 节点就是不支持)。
 *
 * <p><b>模型 ID 与聊天模型不是一套</b>:MiniMax 的聊天模型是 {@code MiniMax-M3}、
 * 图片模型是 {@code MiniMax-H3-Image},所以图片模型有自己的一套别名
 * ({@code app.models.<provider>.image.aliases}),不跟聊天模型的别名混用。
 */
@Component
public class ImageModelRegistry {

    private static final Logger log = LoggerFactory.getLogger(ImageModelRegistry.class);

    /** 图片生成比聊天慢(实测 5~10 秒),HTTP 超时给足 */
    private static final int DEFAULT_TIMEOUT_SECONDS = 240;

    /** 整个配置树 */
    private final ModelCatalogProperties props;

    /** key = "providerName:modelId" → OpenAiImageModel */
    private final Map<String, OpenAiImageModel> imageModels = new ConcurrentHashMap<>();

    public ImageModelRegistry(ModelCatalogProperties props) {
        this.props = props;
        props.getModels().forEach((name, cfg) -> {
            ImageConfig img = cfg.getImage();
            if (img == null) {
                return;
            }
            register(name, img.getModel(), cfg, img);
            if (img.getAliases() != null) {
                img.getAliases().forEach((alias, actual) -> register(name, actual, cfg, img));
            }
            log.info("[image-registry] provider='{}' baseUrl={} model={} size={} aliases={}",
                    name, img.getBaseUrl(), img.getModel(), img.getSize(),
                    img.getAliases() == null ? "{}" : img.getAliases().keySet());
        });
    }

    private void register(String providerName, String modelId, ProviderConfig cfg, ImageConfig img) {
        String key = keyOf(providerName, modelId);
        imageModels.computeIfAbsent(key, k -> build(providerName, modelId, cfg, img));
    }

    /** 该 provider 配了图片生成吗 */
    public boolean supports(String providerName) {
        ProviderConfig cfg = props.getModels().get(providerName);
        return cfg != null && cfg.getImage() != null;
    }

    /**
     * 取图片生成模型。
     *
     * @param providerName provider 名
     * @param modelId      图片模型 ID(或 provider 配置里的图片别名)
     * @return 图片生成模型;没注册过返回 null
     */
    public OpenAiImageModel get(String providerName, String modelId) {
        return imageModels.get(keyOf(providerName, modelId));
    }

    /**
     * 取不到就按 provider 的图片配置动态 build 一个(临时试新模型 ID 用)。
     *
     * <p>和 {@link ChatModelRegistry#getOrBuild} 一个思路:yml 里没预注册的模型,
     * 照样能拿来试 —— 只是启动日志会提示是动态构建的。
     */
    public OpenAiImageModel getOrBuild(String providerName, String modelId) {
        OpenAiImageModel model = imageModels.get(keyOf(providerName, modelId));
        if (model != null) {
            return model;
        }
        ProviderConfig cfg = props.getModels().get(providerName);
        ImageConfig img = (cfg == null) ? null : cfg.getImage();
        if (img == null) {
            return null;
        }
        log.info("[image-registry] 动态构建图片模型: provider='{}' model='{}'", providerName, modelId);
        // ⚠️ 用 computeIfAbsent 而不是 put:并发下两个线程会各建一个模型对象,
        //    后写的覆盖先写的,先拿到返回值的那一方手里的对象不在 map 里。
        return imageModels.computeIfAbsent(keyOf(providerName, modelId),
                k -> build(providerName, modelId, cfg, img));
    }

    /**
     * 解析「模型标识」→ 真实图片模型 ID。
     *
     * <p>规则:别名 → 命中别名表就用别名指向的模型;不是别名就原样当模型 ID
     * (支持临时试一个新模型,不用改 yml)。
     *
     * @param providerName provider 名
     * @param input        别名 / 模型 ID;空 = 用 provider 配置里的默认模型
     */
    public String resolveModelId(String providerName, String input) {
        ImageConfig img = imageConfigOf(providerName);
        if (input == null || input.isBlank()) {
            return img.getModel();
        }
        String probe = input.toLowerCase();
        Map<String, String> aliases = img.getAliases();
        if (aliases != null) {
            String actual = aliases.get(probe);
            if (actual != null) {
                return actual;
            }
            // 别名表在 yml 里是用户手写的,可能写成大写 —— 大小写不敏感
            for (Map.Entry<String, String> e : aliases.entrySet()) {
                if (e.getKey() != null && e.getKey().equalsIgnoreCase(probe)) {
                    return e.getValue();
                }
            }
        }
        return input;
    }

    /** 取 provider 的图片配置,没配就抛(调用方应该先 supports 检查) */
    public ImageConfig imageConfigOf(String providerName) {
        ProviderConfig cfg = props.getModels().get(providerName);
        ImageConfig img = (cfg == null) ? null : cfg.getImage();
        if (img == null) {
            throw new IllegalArgumentException(
                    "provider '" + providerName + "' 没有配置图片生成(app.models." + providerName + ".image)");
        }
        return img;
    }

    private OpenAiImageModel build(String providerName, String modelId, ProviderConfig cfg, ImageConfig img) {
        Integer timeoutSeconds = cfg.getTimeoutSeconds();
        OpenAiImageOptions defaults = OpenAiImageOptions.builder()
                .apiKey(cfg.getApiKey())
                // ⚠️ base-url 必须带 /v1 —— SDK 在后面自己拼 /images/generations
                .baseUrl(img.getBaseUrl())
                .model(modelId)
                .size(img.getSize())
                .n(img.getN())
                // 要 URL(而不是 base64):响应体小得多,落盘时自己去下载那张图
                .responseFormat("url")
                .timeout(Duration.ofSeconds(timeoutSeconds != null && timeoutSeconds > 0
                        ? timeoutSeconds : DEFAULT_TIMEOUT_SECONDS))
                .build();

        return OpenAiImageModel.builder()
                .options(defaults)
                .build();
    }

    private static String keyOf(String provider, String model) {
        return provider + ":" + model;
    }
}
