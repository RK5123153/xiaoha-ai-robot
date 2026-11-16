package com.quanxiaoha.xiaohaairobot.config;

import com.quanxiaoha.xiaohaairobot.config.ModelCatalogProperties.ProviderConfig;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.ai.anthropic.AnthropicChatModel;
import org.springframework.ai.anthropic.AnthropicChatOptions;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.ai.ollama.OllamaChatModel;
import org.springframework.ai.ollama.api.OllamaApi;
import org.springframework.ai.ollama.api.OllamaChatOptions;
import org.springframework.ai.openai.OpenAiChatModel;
import org.springframework.ai.openai.OpenAiChatOptions;
import org.springframework.stereotype.Component;

import java.lang.reflect.Field;
import java.time.Duration;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 根据 application-models.yml 中 app.models.* 配置,启动时构造一组 ChatModel 对象。
 *
 * 设计要点:
 *   - 每个 (provider, model) 组合一个独立 ChatModel,model 已 bake 进 defaultOptions
 *   - 同一 provider 多个 alias 共享 apiKey/baseUrl,但 model 不同时各自独立 ChatModel
 *   - 用 ConcurrentHashMap 缓存以便运行时动态构建(passthrough)
 *   - controller 拿到 (provider, model) 二元组,直接 get,完全不关心协议
 *
 * 加新 alias(99% 的真实需求):
 *   application-models.yml 加一行 alias 即可,Java 不动。
 *   启动时自动为 (provider, 该 alias 对应的真实 model) 构建 ChatModel。
 *
 * 加新 provider(罕见,如 DeepSeek → Moonshot):
 *   1. application-models.yml 加一段 provider 配置
 *   2. Java 在本类 buildChatModel cfg.type 的 switch 里加一个 case(因为 SDK 协议各家不同)
 *
 * 加新 provider TYPE(很罕见,如 anthropic → openai → ollama):
 *   仅需 ChatModelRegistry 加 case。
 */
@Component
public class ChatModelRegistry {

    private static final Logger log = LoggerFactory.getLogger(ChatModelRegistry.class);

    /**
     * 上游 HTTP 请求超时的兜底值(秒)。
     *
     * <p>Spring AI 的 Anthropic 客户端默认 60 秒就掐断,长回答(尤其开着思考链)必挂。
     */
    private static final int DEFAULT_TIMEOUT_SECONDS = 240;

    /** 整个配置树,要保留给"未在 yml 预注册但需要 passthrough"的动态构建用 */
    private final ModelCatalogProperties props;

    /** key = "providerName:modelId" → ChatModel */
    private final Map<String, ChatModel> chatModels = new ConcurrentHashMap<>();

    public ChatModelRegistry(ModelCatalogProperties props) {
        this.props = props;
        props.getModels().forEach(this::initProvider);
        log.info("[model-registry] 启动期共构建 {} 个 ChatModel", chatModels.size());
    }

    /** 对一个 provider 启动:default-model 一次,每个 alias 映射的真实 model 各一次 */
    private void initProvider(String providerName, ProviderConfig cfg) {
        // 1) default-model 必须建
        register(providerName, cfg.getDefaultModel(), cfg);

        // 2) 每个 alias 映射的真实 model 各建一个(同一 model 不同 alias 共享 ChatModel,自动去重)
        if (cfg.getAliases() != null) {
            cfg.getAliases().forEach((alias, actualModel) ->
                    register(providerName, actualModel, cfg));
        }

        log.info("[model-registry] provider='{}' type={} baseUrl={} default={} thinking={} aliases={}",
                providerName, cfg.getType(), cfg.getBaseUrl(), cfg.getDefaultModel(),
                cfg.getThinkingBudgetTokens() == null ? "off" : cfg.getThinkingBudgetTokens() + "tokens",
                cfg.getAliases() == null ? "{}" : cfg.getAliases().keySet());
    }

    /** 把 (provider, model) -> ChatModel 装进 map(去重) */
    private void register(String providerName, String modelId, ProviderConfig cfg) {
        String key = keyOf(providerName, modelId);
        chatModels.computeIfAbsent(key, k -> buildChatModel(providerName, cfg, modelId));
    }

    /** 按 (provider, model) 二元组取 ChatModel;未预注册返回 null(配合 getOrBuild 兜底用) */
    public ChatModel get(String providerName, String modelId) {
        return chatModels.get(keyOf(providerName, modelId));
    }

    /**
     * 取不到时,尝试拿 provider 的默认配置动态 build(临时测新模型 ID 用)。
     * 不会替换 yml 的默认 ChatModel;只往 map 里追加一条新条目。
     */
    public ChatModel getOrBuild(String providerName, String modelId) {
        ChatModel cm = chatModels.get(keyOf(providerName, modelId));
        if (cm != null) return cm;

        ProviderConfig cfg = props.getModels().get(providerName);
        if (cfg == null) return null;

        log.info("[model-registry] 动态构建 passthrough ChatModel: provider='{}' model='{}'",
                providerName, modelId);
        // ⚠️ 用 computeIfAbsent 而不是 put:并发下两个线程会各建一个 ChatModel,
        //    后写的覆盖先写的,先拿到返回值的那一方手里的对象不在 map 里。
        return chatModels.computeIfAbsent(keyOf(providerName, modelId),
                k -> buildChatModel(providerName, cfg, modelId));
    }

    private static String keyOf(String provider, String model) {
        return provider + ":" + model;
    }

    /**
     * 上游 HTTP 请求超时(秒)。
     *
     * <p>yml 没配就退回 {@link #DEFAULT_TIMEOUT_SECONDS}(240 秒)——
     * 不能用 Spring AI 的 60 秒默认值,长回答会被掐断。
     */
    private static int resolveTimeoutSeconds(ProviderConfig cfg) {
        Integer configured = cfg.getTimeoutSeconds();
        return (configured != null && configured > 0) ? configured : DEFAULT_TIMEOUT_SECONDS;
    }

    /** 把 ProviderConfig + 具体 modelId 翻译成真正的 ChatModel。加新协议就在这里加 case。 */
    private ChatModel buildChatModel(String providerName, ProviderConfig cfg, String modelId) {
        return switch (cfg.getType()) {
            case "anthropic" -> buildAnthropic(providerName, cfg, modelId);
            case "openai"    -> buildOpenAi(cfg, modelId);
            case "ollama"    -> buildOllama(cfg, modelId);
            default -> throw new IllegalStateException(
                    "未注册的 provider type: '" + cfg.getType()
                    + "',模型: '" + modelId + "'。请在 ChatModelRegistry.buildChatModel 加 case。");
        };
    }

    private static AnthropicChatModel buildAnthropic(String providerName, ProviderConfig cfg, String modelId) {
        AnthropicChatOptions.Builder builder = AnthropicChatOptions.builder()
                .apiKey(cfg.getApiKey())
                .baseUrl(cfg.getBaseUrl())
                .model(modelId)
                .temperature(cfg.getTemperature())
                .maxTokens(cfg.getMaxTokens())
                // Spring AI 的 Anthropic 客户端默认请求超时只有 60 秒。
                // M3 开着思考链回答一个长问题要 100s+,60 秒会把连接掐断,
                // 报 InterruptedIOException: timeout,正文同样一个字都拿不到。
                .timeout(Duration.ofSeconds(resolveTimeoutSeconds(cfg)));

        // Anthropic extended thinking:>= 1024 tokens 才会真正激活,小于会被 SDK 拒绝
        Long thinkingBudget = cfg.getThinkingBudgetTokens();
        if (thinkingBudget != null && thinkingBudget > 0) {
            // 思考预算是 max_tokens 的一部分,两者必须留出正文的空间。
            // 历史故障:两个都写 4096 → 思考链吃光额度,模型以 stop_reason=max_tokens 结束、
            // 响应里只有 thinking 块没有 text 块,前端渲染出一个空气泡。
            // 这里启动期直接失败,别等到线上才出现「答非所问的空回复」。
            Integer maxTokens = cfg.getMaxTokens();
            if (maxTokens != null && thinkingBudget >= maxTokens) {
                throw new IllegalStateException(String.format(
                        "provider '%s' 配置有误:thinking-budget-tokens(%d) 必须小于 max-tokens(%d)。"
                                + "max_tokens 是「思考 + 正文」的总预算,两者相等会把额度全让给思考链,"
                                + "模型将以 stop_reason=max_tokens 结束且不返回任何正文。",
                        providerName, thinkingBudget, maxTokens));
            }
            builder.thinkingEnabled(thinkingBudget);
        }

        AnthropicChatOptions defaults = builder.build();

        return AnthropicChatModel.builder()
                .options(defaults)
                .build();
    }

    private static OpenAiChatModel buildOpenAi(ProviderConfig cfg, String modelId) {
        OpenAiChatOptions defaults = OpenAiChatOptions.builder()
                .apiKey(cfg.getApiKey())
                .baseUrl(cfg.getBaseUrl())
                .model(modelId)
                .temperature(cfg.getTemperature())
                .maxTokens(cfg.getMaxTokens())
                // Spring AI 的 OpenAI 客户端默认只给 60 秒请求超时。
                // 多模态模型(要先「看」图再回答)比纯文本慢,60 秒容易掐断,
                // 表现是「前端连接错误」而不是内容 —— 和 Anthropic 那边同一个坑。
                .timeout(Duration.ofSeconds(resolveTimeoutSeconds(cfg)))
                .build();

        return OpenAiChatModel.builder()
                .options(defaults)
                .build();
    }

    /**
     * Ollama 本地模型 —— Spring AI 通过它自带的 HTTP client 直接访问 Ollama 的原生 API
     * (不是 OpenAI 兼容路径,而是 Ollama 自己的 /api/chat 接口)。
     *
     * <p>Ollama 不需要 apiKey,所以 {@code api-key} 字段就传个占位串(yml 里填什么都行,反正被忽略)。
     * Ollama 模型名通常是 {@code <name>:<tag>} 格式,比如 qwen3.5:9b,直接原样放 default-model / alias 即可。
     *
     * <p>Spring AI 2.0 Ollama 模块的局限:Builder.model() 只接受 {@code OllamaModel} 枚举(只覆盖已知 Qwen/Llama/Mistral 等),
     * 用户在 Ollama 里 {@code ollama pull} 下来的自定义模型名(比如 qwen3.5:9b)会被拒绝。
     * 这里用反射直接改私有 model 字段绕过这个限制 —— 字段其实底层就是 String,只是 Builder 类型安全给得很死。
     * Spring AI 后续版本如果放开 Builder 接受 String,可以直接删掉这块反射。
     */
    private static OllamaChatModel buildOllama(ProviderConfig cfg, String modelId) {
        OllamaApi api = OllamaApi.builder()
                .baseUrl(cfg.getBaseUrl())
                .build();

        OllamaChatOptions defaults = OllamaChatOptions.builder()
                .temperature(cfg.getTemperature())
                .build();

        // 反射注入用户自定义的模型名
        try {
            Field modelField = OllamaChatOptions.class.getDeclaredField("model");
            modelField.setAccessible(true);
            modelField.set(defaults, modelId);
        } catch (ReflectiveOperationException e) {
            throw new IllegalStateException(
                    "Ollama model 反射注入失败(模型名=" + modelId + "),可能是 Spring AI 版本变了字段名", e);
        }

        return OllamaChatModel.builder()
                .ollamaApi(api)
                .options(defaults)
                .build();
    }
}
