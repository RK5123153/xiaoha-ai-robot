package com.quanxiaoha.xiaohaairobot.config;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.stereotype.Component;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * 集中描述所有 AI 模型 provider 的配置。
 *
 * <p>加新模型只需在 application.yml 的 app.models 下加一段;前提是新 provider 的 type
 * 已经在 {@link ChatModelRegistry#buildChatModel} 的 switch 里支持。
 */
@Component
@ConfigurationProperties(prefix = "app")
public class ModelCatalogProperties {

    /** 不传 ?model 时使用的 provider 名,必须对应 models 里的一个 key。 */
    private String defaultProvider;

    /** key = provider 名,value = provider 详细配置。LinkedHashMap 保留 yml 里的顺序,日志打印更直观。 */
    private Map<String, ProviderConfig> models = new LinkedHashMap<>();

    public String getDefaultProvider() {
        return defaultProvider;
    }

    public void setDefaultProvider(String defaultProvider) {
        this.defaultProvider = defaultProvider;
    }

    public Map<String, ProviderConfig> getModels() {
        return models;
    }

    public void setModels(Map<String, ProviderConfig> models) {
        this.models = models;
    }

    /**
     * 默认 provider 的默认模型名 —— 拿不到时返回 null。
     *
     * <p>用在两处:归档时给「provider 没回传模型名」兜底,以及新建会话时给空会话记一个模型名。
     */
    public String resolveDefaultModel() {
        if (defaultProvider == null || defaultProvider.isBlank()) {
            return null;
        }
        ProviderConfig cfg = models.get(defaultProvider);
        return (cfg == null) ? null : cfg.getDefaultModel();
    }

    /**
     * 某个 provider <b>当前能不能用</b> —— 配了,而且有 api-key。
     *
     * <p>模型清单({@code t_ai_model})只管「展示」,连不连得上得看这里:
     * 清单里完全可能列着一个当前环境没配 key 的模型(比如 deepseek 的 key 只有生产环境有),
     * 那种模型<b>不能</b>出现在给用户挑的列表里。
     *
     * @param provider provider 名(对应 {@code app.models.<provider>})
     * @return true = 现在调得通
     */
    public boolean isProviderReady(String provider) {
        if (provider == null || provider.isBlank()) {
            return false;
        }
        ProviderConfig cfg = models.get(provider);
        return cfg != null && cfg.getApiKey() != null && !cfg.getApiKey().isBlank();
    }

    /** 单个 provider 的配置(对应 yml 里 models.<name>.* 节点) */
    public static class ProviderConfig {
        /** Spring AI starter 类型:目前支持 "anthropic" / "openai" / "ollama"。 */
        private String type;
        /** 厂商 API base URL。 */
        private String baseUrl;
        /** 厂商 API key(生产环境建议挪到 ANTHROPIC_API_KEY / DEEPSEEK_API_KEY 这种环境变量)。 */
        private String apiKey;
        /** 该 provider 默认采样温度,builder 时塞进 defaultOptions。 */
        private Double temperature;
        /** 该 provider 默认最大输出 token,builder 时塞进 defaultOptions。 */
        private Integer maxTokens;
        /**
         * 该 provider 的上游 HTTP 请求超时(秒)。
         *
         * <p>Spring AI 的 Anthropic 客户端默认只有 60 秒请求超时,长回答(尤其开着思考链)会被掐断成
         * {@code InterruptedIOException: timeout},正文一个字都拿不到 —— 这里默认放大到 240 秒。
         */
        private Integer timeoutSeconds;
        /** 该 provider 内部的默认模型 ID(?model=provider 名 时使用)。 */
        private String defaultModel;
        /** 用户别名 → 真实模型 ID 的映射,key 不区分大小写。 */
        private Map<String, String> aliases = new LinkedHashMap<>();
        /**
         * 该 provider 的图片生成配置(文生图等,见 {@code /v10/ai/text2img})。
         *
         * <p>单独开节点:图片和聊天的接口路径、模型名、参数都不同,混在一起迟早配串。
         * 没配这个节点的 provider 就是「不支持图片生成」。
         */
        private ImageConfig image;
        /**
         * 该 provider 的联网搜索配置(见 {@code /chat/completion} 的 networkSearch 参数)。
         *
         * <p>⚠️ 没配这个节点 = 该 provider 的模型<b>不支持</b>联网搜索:请求带 networkSearch=true
         * 会直接 400,不会静默降级成「没搜」。
         */
        private WebSearchConfig webSearch;
        /**
         * Anthropic extended thinking 的 token 预算。
         * <p>null 或 0 → 不启用;>= 1024 → 启用。目前只对 AnthropicChatOptions 有意义(type=anthropic 时生效)。
         */
        private Long thinkingBudgetTokens;

        public String getType() { return type; }
        public void setType(String type) { this.type = type; }
        public String getBaseUrl() { return baseUrl; }
        public void setBaseUrl(String baseUrl) { this.baseUrl = baseUrl; }
        public String getApiKey() { return apiKey; }
        public void setApiKey(String apiKey) { this.apiKey = apiKey; }
        public Double getTemperature() { return temperature; }
        public void setTemperature(Double temperature) { this.temperature = temperature; }
        public Integer getMaxTokens() { return maxTokens; }
        public void setMaxTokens(Integer maxTokens) { this.maxTokens = maxTokens; }

        public Integer getTimeoutSeconds() { return timeoutSeconds; }
        public void setTimeoutSeconds(Integer timeoutSeconds) { this.timeoutSeconds = timeoutSeconds; }
        public String getDefaultModel() { return defaultModel; }
        public void setDefaultModel(String defaultModel) { this.defaultModel = defaultModel; }
        public Map<String, String> getAliases() { return aliases; }
        public void setAliases(Map<String, String> aliases) { this.aliases = aliases; }

        public Long getThinkingBudgetTokens() { return thinkingBudgetTokens; }
        public void setThinkingBudgetTokens(Long thinkingBudgetTokens) { this.thinkingBudgetTokens = thinkingBudgetTokens; }

        public ImageConfig getImage() { return image; }
        public void setImage(ImageConfig image) { this.image = image; }

        public WebSearchConfig getWebSearch() { return webSearch; }
        public void setWebSearch(WebSearchConfig webSearch) { this.webSearch = webSearch; }

        /**
         * 该 provider 的视频生成配置(图生视频,见 {@code /v12/ai/text2video})。
         *
         * <p>视频生成是异步任务制:提交拿 task_id,再轮询状态。没配这个节点的 provider 不支持视频生成。
         */
        private VideoConfig video;

        public VideoConfig getVideo() { return video; }
        public void setVideo(VideoConfig video) { this.video = video; }
    }

    /**
     * 一个 provider 的视频生成配置(对应 yml 里 {@code models.<name>.video.*})。
     *
     * <p>MiniMax 原生视频接口(没有 OpenAI 兼容协议):{@code POST {base-url}/v1/video_generation} 提交任务,
     * {@code GET {base-url}/v1/query/video_generation?task_id=} 查状态。
     */
    public static class VideoConfig {
        /** 视频接口的根地址(注意:不带 /v1,路径是 /v1/video_generation) */
        private String baseUrl;
        /** 视频模型 ID */
        private String model;
        /** 视频时长(秒) */
        private Integer duration;
        /** 分辨率(720P / 1080P) */
        private String resolution;
        /** 轮询间隔(秒)—— 查任务状态时隔多久问一次 */
        private Integer pollIntervalSeconds;

        public String getBaseUrl() { return baseUrl; }
        public void setBaseUrl(String baseUrl) { this.baseUrl = baseUrl; }
        public String getModel() { return model; }
        public void setModel(String model) { this.model = model; }
        public Integer getDuration() { return duration; }
        public void setDuration(Integer duration) { this.duration = duration; }
        public String getResolution() { return resolution; }
        public void setResolution(String resolution) { this.resolution = resolution; }
        public Integer getPollIntervalSeconds() { return pollIntervalSeconds; }
        public void setPollIntervalSeconds(Integer pollIntervalSeconds) { this.pollIntervalSeconds = pollIntervalSeconds; }
    }

    /**
     * 一个 provider 的图片生成配置(对应 yml 里 {@code models.<name>.image.*})。
     *
     * <p>用 OpenAI 兼容协议调用 {@code POST {base-url}/images/generations},直接用 Spring AI 的
     * {@code OpenAiImageModel},不需要厂商 SDK。
     */
    public static class ImageConfig {
        /**
         * 图片生成接口的根地址。
         *
         * <p>⚠️ 必须带 {@code /v1}:SDK 会在 base-url 后面自己拼 {@code /images/generations},
         * 漏了会 404。
         */
        private String baseUrl;
        /** 图片模型 ID(比如 {@code MiniMax-H3-Image}) */
        private String model;
        /** 默认分辨率,格式「宽x高」(比如 {@code 1024x1024}) */
        private String size;
        /** 默认生成张数 */
        private Integer n;
        /** 别名 → 真实图片模型 ID(和聊天模型的 aliases 分开,避免两边撞名) */
        private Map<String, String> aliases = new LinkedHashMap<>();

        public String getBaseUrl() { return baseUrl; }
        public void setBaseUrl(String baseUrl) { this.baseUrl = baseUrl; }
        public String getModel() { return model; }
        public void setModel(String model) { this.model = model; }
        public String getSize() { return size; }
        public void setSize(String size) { this.size = size; }
        public Integer getN() { return n; }
        public void setN(Integer n) { this.n = n; }
        public Map<String, String> getAliases() { return aliases; }
        public void setAliases(Map<String, String> aliases) { this.aliases = aliases; }
    }

    /**
     * 一个 provider 的联网搜索配置(对应 yml 里 {@code models.<name>.web-search.*})。
     *
     * <p>「联网搜索」在不同厂商那儿是两套完全不同的机制,所以配置里只放<b>协议差异</b>那一部分,
     * 走哪套由 {@code type} 决定(见 {@code WebSearchSupport}):
     * <ul>
     *   <li>{@code type: openai} —— 往请求体里塞厂商自己的开关(阿里百炼是 {@code enable_search: true});</li>
     *   <li>{@code type: anthropic} —— 用 Anthropic 原生的 web search 工具(服务端托管的搜索)。</li>
     * </ul>
     *
     * <p>⚠️ 别把这个节点配成「开了就一定能用」:厂商得真的支持这个参数才行,
     * 不支持时厂商会直接报错(而不是忽略)。配之前先看厂商文档。
     */
    public static class WebSearchConfig {

        /** 是否启用联网搜索;false / 不配 = 该 provider 的模型不支持联网搜索 */
        private Boolean enabled = false;

        /**
         * OpenAI 兼容协议:往请求体里额外加的字段。
         *
         * <p>不配就用默认的 {@code {"enable_search": true}}(阿里百炼的写法)。
         */
        private Map<String, Object> body = new LinkedHashMap<>();

        /** Anthropic 协议:一次回答里最多允许搜索几次(不配 = 用厂商默认) */
        private Integer maxUses;

        public Boolean getEnabled() { return enabled; }
        public void setEnabled(Boolean enabled) { this.enabled = enabled; }
        public Map<String, Object> getBody() { return body; }
        public void setBody(Map<String, Object> body) { this.body = body; }
        public Integer getMaxUses() { return maxUses; }
        public void setMaxUses(Integer maxUses) { this.maxUses = maxUses; }
    }
}
