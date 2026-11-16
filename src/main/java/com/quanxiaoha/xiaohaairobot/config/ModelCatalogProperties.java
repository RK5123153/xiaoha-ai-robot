package com.quanxiaoha.xiaohaairobot.config;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.stereotype.Component;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * 集中描述所有 AI 模型 provider 的配置。
 *
 * 加新模型只需在 application.yml 的 app.models 下加一段：
 * <pre>
 * app:
 *   models:
 *     deepseek:
 *       type: openai
 *       base-url: https://api.deepseek.com
 *       ...
 * </pre>
 *
 * 前提是新 provider 的 type 已经在 {@link ChatModelRegistry#buildChatModel} 的 switch 里支持。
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
         * <p>Spring AI 的 Anthropic 客户端默认只有 <b>60 秒</b>请求超时,长回答(尤其是
         * 开着思考链的 MiniMax-M3)会被掐断成 {@code InterruptedIOException: timeout},
         * 正文一个字都拿不到 —— 表现同样是「前端报错」。这里默认放大到 240 秒。
         */
        private Integer timeoutSeconds;
        /** 该 provider 内部的默认模型 ID(?model=provider 名 时使用)。 */
        private String defaultModel;
        /** 用户别名 → 真实模型 ID 的映射,key 不区分大小写。 */
        private Map<String, String> aliases = new LinkedHashMap<>();
        /**
         * 该 provider 的<b>图片生成</b>配置(文生图等,见 {@code /v10/ai/text2img})。
         *
         * <p>为什么单独开一个节点、而不是复用上面的 chat 字段:
         * 聊天模型和图片模型是两套东西 —— 接口路径不同(OpenAI 兼容的
         * {@code /chat/completions} vs {@code /images/generations})、模型名不同、
         * 参数不同(分辨率 vs 温度)。混在一起迟早会配串。
         *
         * <p>没配这个节点的 provider 就是「不支持图片生成」。
         */
        private ImageConfig image;
        /**
         * Anthropic extended thinking 的 token 预算。
         * <p>null 或 0 → 不启用;>= 1024 → 启用 thinking 并分配该数量的独立 thinking budget。
         * <p>目前 Spring AI 2.0 只对 AnthropicChatOptions 有意义(provider type=anthropic 时生效)。
         * OpenAI provider 加了 thinking 字段后再扩展,本字段对它们是 no-op。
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

        /**
         * 该 provider 的<b>视频生成</b>配置(图生视频,见 {@code /v12/ai/text2video})。
         *
         * <p>视频生成是<b>异步任务制</b>:提交拿 task_id,再轮询状态。
         * 这里没配这个节点的 provider 就是「不支持视频生成」。
         */
        private VideoConfig video;

        public VideoConfig getVideo() { return video; }
        public void setVideo(VideoConfig video) { this.video = video; }
    }

    /**
     * 一个 provider 的视频生成配置(对应 yml 里 {@code models.<name>.video.*})。
     *
     * <p>用的是 MiniMax 的原生视频接口(不是 OpenAI 兼容协议 —— 没有这个协议):
     * {@code POST {base-url}/v1/video_generation} 提交任务,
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
     * <p>用 OpenAI 兼容协议调用 {@code POST {base-url}/images/generations}。
     * MiniMax 实测可用(模型 {@code MiniMax-H3-Image} / {@code MiniMax-H3-Image-Highspeed}),
     * 所以<b>不需要</b>引入厂商 SDK,直接用 Spring AI 的 {@code OpenAiImageModel} 就行。
     */
    public static class ImageConfig {
        /**
         * 图片生成接口的根地址。
         *
         * <p>⚠️ <b>必须带 {@code /v1}</b>:OpenAI Java SDK 在 base-url 后面自己拼
         * {@code /images/generations},写成 {@code https://api.minimaxi.com} 会打到
         * {@code https://api.minimaxi.com/images/generations} → 404。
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
}
