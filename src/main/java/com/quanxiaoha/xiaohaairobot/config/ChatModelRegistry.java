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
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;
import org.springframework.web.server.ResponseStatusException;

import java.lang.reflect.Field;
import java.time.Duration;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * 根据 application-models.yml 中 app.models.* 配置,启动时构造一组 ChatModel 对象。
 *
 * <p>每个 (provider, model) 一个独立 ChatModel,用 ConcurrentHashMap 缓存以便运行时动态构建;
 * 加新 provider 只需在 {@link #buildChatModel} 的 switch 里加一个 case。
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

    /**
     * 每个 provider 最多动态构建多少个模型(passthrough 的那些)。
     *
     * <p>⚠️ 不是模型本身有多占地方 —— 是<b>每个模型都带一套自己的 HTTP 客户端</b>:
     * 厂商 SDK 在 new ChatModel 时会建同步 + 异步两个客户端,每个带连接池和线程池。
     * 模型名又是调用方给的,什么都能传,不设上限的话资源会被撑爆。
     *
     * <p>32 个够用了:「临时试一个新模型 ID」这个场景,谁也不会同时试 32 个不同的。
     */
    public static final int MAX_DYNAMIC_MODELS = 32;

    /** 整个配置树,要保留给"未在 yml 预注册但需要 passthrough"的动态构建用 */
    private final ModelCatalogProperties props;

    /** key = "providerName:modelId" → ChatModel(yml 里预注册的 + 动态构建的,合在一起查) */
    private final Map<String, ChatModel> chatModels = new ConcurrentHashMap<>();

    /**
     * key = "providerName" → 该 provider 动态构建(passthrough)的模型数。
     *
     * <p>⚠️ <b>为什么要数</b>:每建一个 ChatModel,厂商 SDK 都会建<b>自己的一整套 HTTP 客户端</b>
     * (Anthropic:同步 + 异步各一个;OpenAI:同样两个),每个客户端带着连接池和线程池。
     * 而模型名是<b>调用方给的</b>({@code ?model=} / 请求体里的 modelName),什么都能传 ——
     * 一串乱传的模型名就能让服务不停建新客户端,连接和线程跟着涨。
     * 所以「临时试新模型」这条路必须设个上限。
     */
    private final Map<String, AtomicInteger> dynamicCounts = new ConcurrentHashMap<>();

    public ChatModelRegistry(ModelCatalogProperties props) {
        this.props = props;
        props.getModels().forEach(this::initProvider);
        log.info("[model-registry] 启动期共构建 {} 个 ChatModel", chatModels.size());
    }

    /** 对一个 provider 启动:default-model 一次,每个 alias 映射的真实 model 各一次 */
    private void initProvider(String providerName, ProviderConfig cfg) {
        register(providerName, cfg.getDefaultModel(), cfg);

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
     *
     * @throws ResponseStatusException 该 provider 下动态构建的模型已达上限(见 {@link #MAX_DYNAMIC_MODELS})
     */
    public ChatModel getOrBuild(String providerName, String modelId) {
        ChatModel cm = chatModels.get(keyOf(providerName, modelId));
        if (cm != null) return cm;

        ProviderConfig cfg = props.getModels().get(providerName);
        if (cfg == null) return null;

        // ⚠️ 先占一个名额再构建:并发时两个线程可能同时看到「还有空位」,
        //    各自建一个 —— 用 incrementAndGet 抢,超了就把名额还回去。
        AtomicInteger counter = dynamicCounts.computeIfAbsent(providerName, k -> new AtomicInteger());
        int used = counter.incrementAndGet();
        if (used > MAX_DYNAMIC_MODELS) {
            counter.decrementAndGet();
            throw new ResponseStatusException(HttpStatus.TOO_MANY_REQUESTS, String.format(
                    "provider '%s' 下临时构建的模型已达上限(%d 个):每个模型都会带一套自己的 HTTP 客户端"
                            + "(连接池 + 线程池),不设上限的话乱传模型名就能把它们撑爆。"
                            + "请改用已登记的模型名(yml 里的别名,或 GET /v13/models 里的 code)。",
                    providerName, MAX_DYNAMIC_MODELS));
        }

        log.info("[model-registry] 动态构建 passthrough ChatModel: provider='{}' model='{}' ({}/{})",
                providerName, modelId, used, MAX_DYNAMIC_MODELS);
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
                // Spring AI 的 Anthropic 客户端默认请求超时只有 60 秒,M3 开思考链回答长问题要 100s+,
                // 60 秒会掐断连接并抛 InterruptedIOException: timeout,正文一个字都拿不到。
                .timeout(Duration.ofSeconds(resolveTimeoutSeconds(cfg)));

        // Anthropic extended thinking:>= 1024 tokens 才会真正激活,小于会被 SDK 拒绝
        Long thinkingBudget = cfg.getThinkingBudgetTokens();
        if (thinkingBudget != null && thinkingBudget > 0) {
            // ⚠️ 思考预算是 max_tokens 的一部分:两个都写 4096 → 思考链吃光额度,模型以
            // stop_reason=max_tokens 结束、响应里只有 thinking 块没有 text 块,前端渲染出空气泡。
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
                // Spring AI 的 OpenAI 客户端默认只给 60 秒请求超时,多模态模型比纯文本慢,容易掐断
                // (表现为「前端连接错误」而不是内容)—— 和 Anthropic 那边同一个坑。
                .timeout(Duration.ofSeconds(resolveTimeoutSeconds(cfg)))
                .build();

        return OpenAiChatModel.builder()
                .options(defaults)
                .build();
    }

    /**
     * Ollama 本地模型 —— 走 Ollama 原生的 {@code /api/chat} 接口(不是 OpenAI 兼容路径);不需要 apiKey。
     *
     * <p>⚠️ Spring AI 2.0 的 {@code OllamaChatOptions.Builder.model()} 只接受枚举常量,
     * 自定义模型名(如 {@code qwen3.5:9b})会被拒 —— 这里用反射直接改私有 model 字段绕过。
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
