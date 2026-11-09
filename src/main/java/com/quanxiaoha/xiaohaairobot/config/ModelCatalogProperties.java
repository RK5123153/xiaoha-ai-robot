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
        /** Spring AI starter 类型:目前支持 "anthropic" / "openai"。 */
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
    }
}
