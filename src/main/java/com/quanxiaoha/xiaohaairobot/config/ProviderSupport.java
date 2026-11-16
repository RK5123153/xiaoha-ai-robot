package com.quanxiaoha.xiaohaairobot.config;

import com.quanxiaoha.xiaohaairobot.config.ModelCatalogProperties.ProviderConfig;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;
import org.springframework.web.server.ResponseStatusException;

import java.util.ArrayList;
import java.util.List;

/**
 * provider 的「守门人」—— 把「这个 provider 配了没 / 支不支持这个能力 / 配 key 了没」
 * 这三类检查收在一处。
 *
 * <p><b>为什么抽出来</b>:这三个检查在三个控制器里各写了一份,
 * 结构一模一样、只有错误文案措辞不同(图片/多模态/视频)。
 * 更糟的是:<b>六个聊天路径一个都没做这些检查</b> ——
 * 聊天模型的 key 没配时,错误由厂商以 401 的形式返回,前端看到的是一句
 * 「AuthenticationError」,没人知道是「配置漏了」。
 *
 * <p><b>设计取舍</b>:这里直接抛 {@link ResponseStatusException}——
 * 本项目所有控制器的错误出口都是它,统一在这里抛,错误形状才一致。
 * (它属于 HTTP 适配层的东西混进了 config 包,这是个已知的取舍;
 *  真要分层,应该把异常类型下沉到 service 层、由 {@code @RestControllerAdvice} 翻译。)
 */
@Component
public class ProviderSupport {

    private final ModelCatalogProperties catalog;

    public ProviderSupport(ModelCatalogProperties catalog) {
        this.catalog = catalog;
    }

    /**
     * 校验 provider 存在。
     *
     * @param providerName provider 名
     * @return 该 provider 的配置
     * @throws ResponseStatusException provider 不存在(400)
     */
    public ProviderConfig requireProvider(String providerName) {
        ProviderConfig cfg = catalog.getModels().get(providerName);
        if (cfg == null) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST,
                    "provider '" + providerName + "' 在 app.models 里没有配置");
        }
        return cfg;
    }

    /**
     * 校验 provider 配了 API key。
     *
     * <p>没有这一步,厂商会返回 401 —— 前端只能看到一句英文的认证错误,
     * 没人知道是「环境变量没配」。
     *
     * @throws ResponseStatusException key 没配(503)
     */
    public void requireApiKey(String providerName) {
        ProviderConfig cfg = requireProvider(providerName);
        if (cfg.getApiKey() == null || cfg.getApiKey().isBlank()) {
            throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, String.format(
                    "provider '%s' 没有配置 API key(app.models.%s.api-key),厂商会直接拒绝(401)。"
                            + "请设置对应的环境变量后重试",
                    providerName, providerName));
        }
    }

    /**
     * 校验 provider 支持某个能力(配了对应的子节点)。
     *
     * @param providerName provider 名
     * @param capability  能力名(用于错误文案,比如「图片生成」「视频生成」)
     * @throws ResponseStatusException 不支持该能力(400)
     */
    public void requireCapability(String providerName, String capability) {
        ProviderConfig cfg = requireProvider(providerName);
        if (!supports(providerName, capability)) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, String.format(
                    "provider '%s' 不支持%s(app.models.%s.<能力> 没配)。"
                            + "当前支持%s的 provider:%s",
                    providerName, capability, providerName, capability, supportedProviders(capability)));
        }
    }

    /**
     * 该 provider 支不支持某个能力。
     *
     * @param capability 能力名:{@code "图片生成"} / {@code "视频生成"} / {@code "聊天"}
     */
    public boolean supports(String providerName, String capability) {
        ProviderConfig cfg = catalog.getModels().get(providerName);
        if (cfg == null) {
            return false;
        }
        return switch (capability) {
            case "图片生成" -> cfg.getImage() != null;
            case "视频生成" -> cfg.getVideo() != null;
            default -> cfg.getDefaultModel() != null;
        };
    }

    /** 当前支持某个能力的 provider 列表(报错时提示用) */
    public List<String> supportedProviders(String capability) {
        List<String> names = new ArrayList<>();
        catalog.getModels().forEach((name, cfg) -> {
            if (supports(name, capability)) {
                names.add(name);
            }
        });
        return names;
    }
}
