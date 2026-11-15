package com.quanxiaoha.xiaohaairobot.controller;

import com.quanxiaoha.xiaohaairobot.config.ChatClientConfig;
import com.quanxiaoha.xiaohaairobot.config.ChatModelRouter;
import com.quanxiaoha.xiaohaairobot.config.ChatModelRouter.Resolved;
import com.quanxiaoha.xiaohaairobot.config.ModelCatalogProperties;
import com.quanxiaoha.xiaohaairobot.config.MultimodalProperties;
import com.quanxiaoha.xiaohaairobot.support.ChatContentSupport;
import com.quanxiaoha.xiaohaairobot.support.MediaSupport;
import com.quanxiaoha.xiaohaairobot.support.SseChatSupport;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.annotation.Resource;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.ai.chat.messages.Message;
import org.springframework.ai.chat.messages.SystemMessage;
import org.springframework.ai.chat.messages.UserMessage;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.prompt.Prompt;
import org.springframework.ai.content.Media;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.multipart.MultipartFile;
import org.springframework.web.server.ResponseStatusException;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import java.util.List;

/**
 * 多模态(看图说话)—— 输入一张图片,让多模态模型识别 / 描述图片里的东西。
 *
 * <p><b>核心链路</b>(和纯文本那条链路的唯一区别就是多了个 {@link Media}):
 * <pre>
 *   图片(URL / classpath / 上传文件)
 *        ↓  MediaSupport 解析成 Media(顺带推断 MIME、校验大小和类型)
 *   UserMessage.builder().text(问题).media(图片)
 *        ↓
 *   Prompt = [SystemMessage(角色)] + [UserMessage(问题 + 图片)]
 *        ↓  chatModel.stream(prompt)
 *   SSE 事件流(正文 / 思考链 / 错误,和项目其它路径完全一致)
 * </pre>
 *
 * <p><b>图片是怎么传给模型的</b>(Spring AI 2.0 的 OpenAI 协议转换器):
 * <ul>
 *   <li>本地图片 / 上传文件 → 读成字节 → base64 → {@code data:image/png;base64,...}</li>
 *   <li>网络图片 URL → 原样放进 {@code image_url.url},由模型服务自己去拉</li>
 * </ul>
 * 最终请求体里长这样:
 * <pre>
 *   "content": [
 *     {"type":"text","text":"图片里面是什么东西"},
 *     {"type":"image_url","image_url":{"url":"data:image/png;base64,iVBORw0K..."}}
 *   ]
 * </pre>
 *
 * <p><b>为什么必须用支持图片的模型</b>:纯文本模型(minimax:M3、deepseek 等)收到
 * {@code image_url} 会直接报错。所以本接口默认走 {@code app.multimodal.default-model}
 * (阿里百炼的 qwen3.5-omni-flash),并用 {@code app.multimodal.vision-providers}
 * 白名单做前置校验 —— 选错模型时直接给一句人话,而不是把厂商的原始错误甩给前端。
 *
 * <p><b>本路径无状态</b>:不接 {@code ChatMemory}。原因:聊天记忆里只存文本,
 * 图片存不进去 —— 下一轮模型会看到「用户问了什么」却看不到那张图,上下文对不上,
 * 反而更迷惑。要连着看图,前端每次都把图带上。
 *
 * <p><b>接口</b>:
 * <ul>
 *   <li>{@code GET /v9/ai/generateStream?message=...&image=...} —— 流式(SSE)</li>
 *   <li>{@code GET /v9/ai/generate?message=...&image=...} —— 同步,一次性返回</li>
 *   <li>{@code POST /v9/ai/generateStream}(multipart: file + message)—— 上传图片 + 流式</li>
 * </ul>
 *
 * <p>调用示例:
 * <pre>
 *   # 内置示例图(湖畔人像)
 *   http://localhost:8080/v9/ai/generateStream?message=图片里面是什么东西
 *   # 换成自己的图(网络图片)
 *   http://localhost:8080/v9/ai/generateStream?message=这是什么花&image=https://.../flower.jpg
 *   # 换成自己的图(classpath 里的其他图)
 *   http://localhost:8080/v9/ai/generateStream?message=这是什么&image=classpath:images/cat.png
 * </pre>
 */
@RestController
@RequestMapping("/v9/ai")
@Tag(name = "对话 · 多模态(看图说话)", description = "/v9/ai/** —— 带图片提问,让多模态模型识别 / 描述图片内容")
public class MultimodalController {

    private static final Logger log = LoggerFactory.getLogger(MultimodalController.class);

    /** 模型路由:把 {@code ?model=} 解析成 (provider, 模型 ID) */
    @Resource
    private ChatModelRouter router;

    /** 模型目录:用来查 provider 有没有配 API key */
    @Resource
    private ModelCatalogProperties catalog;

    /** 多模态配置(app.multimodal.*):默认模型、默认图片、支持图片的 provider 白名单 */
    @Resource
    private MultimodalProperties multimodal;

    /**
     * SSE 整条流的超时(毫秒),来自 {@code app.sse-timeout-ms}。
     *
     * <p>多模态模型要先「看」图再回答,比纯文本慢一些,这个时限是整条流的总时限。
     */
    @Value("${app.sse-timeout-ms:300000}")
    private long sseTimeoutMs;

    // ────────────────────────── 流式 ──────────────────────────

    /**
     * 流式对话:带图片提问,SSE 输出。
     *
     * @param message     问什么(默认「图片里面是什么东西」)
     * @param image       图片来源:URL / {@code classpath:xxx} / {@code file:xxx} / 内置示例图简称;
     *                    留空 = 用内置示例图
     * @param model       模型标识(默认用 {@code app.multimodal.default-model})
     * @param system      本次请求临时换角色(可选)
     * @param temperature 本次请求临时改采样温度(可选)
     * @param maxTokens   本次请求临时改输出上限(可选)
     */
    @GetMapping(value = "/generateStream", produces = MediaType.TEXT_EVENT_STREAM_VALUE)
    public SseEmitter generateStream(
            @RequestParam(value = "message", defaultValue = "图片里面是什么东西") String message,
            @RequestParam(value = "image", defaultValue = "") String image,
            @RequestParam(value = "model", defaultValue = "") String model,
            @RequestParam(value = "system", defaultValue = "") String system,
            @RequestParam(value = "temperature", required = false) Double temperature,
            @RequestParam(value = "maxTokens", required = false) Integer maxTokens) {
        Media media = resolveMedia(image);
        Resolved r = resolveModel(model);
        ChatModel chatModel = router.chatModelOf(r);

        log.info("[v9-stream] provider={} model={} image={} message='{}'",
                r.provider(), r.model(), describe(image, media), abbr(message));

        Prompt prompt = buildPrompt(chatModel, r, message, system, media, temperature, maxTokens);
        SseEmitter emitter = new SseEmitter(sseTimeoutMs);
        SseChatSupport.pump(
                chatModel.stream(prompt),
                emitter,
                // 本路径无状态,没有记忆要写回
                answer -> { },
                reason -> log.warn("[v9-stream] 没有正文输出,finishReason={} → {}",
                        reason, ChatContentSupport.emptyAnswerTip(reason)));
        return emitter;
    }

    /**
     * 流式对话:<b>上传</b>图片(而不是给个路径)。
     *
     * <p>前端用 {@code fetch} + FormData 发,再用 ReadableStream 读 SSE ——
     * 浏览器的 {@code EventSource} 只支持 GET,发不了 multipart。
     *
     * @param file 上传的图片
     */
    @PostMapping(value = "/generateStream", produces = MediaType.TEXT_EVENT_STREAM_VALUE)
    public SseEmitter uploadAndGenerateStream(
            @RequestParam("file") MultipartFile file,
            @RequestParam(value = "message", defaultValue = "图片里面是什么东西") String message,
            @RequestParam(value = "model", defaultValue = "") String model,
            @RequestParam(value = "system", defaultValue = "") String system,
            @RequestParam(value = "temperature", required = false) Double temperature,
            @RequestParam(value = "maxTokens", required = false) Integer maxTokens) {
        Media media = toMedia(() -> MediaSupport.fromMultipart(file));
        Resolved r = resolveModel(model);
        ChatModel chatModel = router.chatModelOf(r);

        log.info("[v9-upload] provider={} model={} file={} size={}B message='{}'",
                r.provider(), r.model(), file.getOriginalFilename(), file.getSize(), abbr(message));

        Prompt prompt = buildPrompt(chatModel, r, message, system, media, temperature, maxTokens);
        SseEmitter emitter = new SseEmitter(sseTimeoutMs);
        SseChatSupport.pump(
                chatModel.stream(prompt),
                emitter,
                answer -> { },
                reason -> log.warn("[v9-upload] 没有正文输出,finishReason={} → {}",
                        reason, ChatContentSupport.emptyAnswerTip(reason)));
        return emitter;
    }

    // ────────────────────────── 同步 ──────────────────────────

    /**
     * 同步对话:带图片提问,一次性返回结果。
     *
     * <p>多模态模型并非「只支持流式」—— 走 OpenAI 兼容协议时同步调用同样可用,
     * 拿不到流式分片、又不想接 SSE 的场景用这个。
     */
    @GetMapping("/generate")
    public String generate(
            @RequestParam(value = "message", defaultValue = "图片里面是什么东西") String message,
            @RequestParam(value = "image", defaultValue = "") String image,
            @RequestParam(value = "model", defaultValue = "") String model,
            @RequestParam(value = "system", defaultValue = "") String system,
            @RequestParam(value = "temperature", required = false) Double temperature,
            @RequestParam(value = "maxTokens", required = false) Integer maxTokens) {
        Media media = resolveMedia(image);
        Resolved r = resolveModel(model);
        ChatModel chatModel = router.chatModelOf(r);

        log.info("[v9-sync] provider={} model={} image={} message='{}'",
                r.provider(), r.model(), describe(image, media), abbr(message));

        ChatResponse response = chatModel.call(buildPrompt(chatModel, r, message, system, media, temperature, maxTokens));
        String answer = ChatContentSupport.extractAnswer(response);
        if (answer.isBlank()) {
            String reason = ChatContentSupport.extractFinishReason(response);
            log.warn("[v9-sync] 没有正文输出,finishReason={}", reason);
            throw new ResponseStatusException(HttpStatus.INTERNAL_SERVER_ERROR,
                    ChatContentSupport.emptyAnswerTip(reason));
        }
        return answer;
    }

    // ────────────────────────── 内部方法 ──────────────────────────

    /** 解析图片来源;参数为空时用内置示例图 */
    private Media resolveMedia(String image) {
        String ref = (image == null || image.isBlank()) ? multimodal.getDefaultImage() : image;
        return toMedia(() -> MediaSupport.fromReference(ref));
    }

    /**
     * 把「解析图片」可能抛的 IllegalArgumentException 翻译成 400。
     *
     * <p>不翻译的话前端只会看到一个 500 + 一句 Java 异常栈,
     * 而这里的原因(类型不对 / 太大)都是调用方能自己改的。
     */
    private Media toMedia(java.util.function.Supplier<Media> supplier) {
        try {
            return supplier.get();
        }
        catch (IllegalArgumentException e) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, e.getMessage(), e);
        }
    }

    /**
     * 解析并校验模型。
     *
     * <p>三道校验,都是为了<b>把厂商的原始错误翻译成人话</b>:
     * <ol>
     *   <li>provider 必须配了 API key —— 否则厂商返回 401,前端看不出是没配 key</li>
     *   <li>provider 必须在多模态白名单里 —— 否则纯文本模型收到图片直接报错</li>
     *   <li>模型 ID 必须在 app.models 里能查到 —— 否则路由直接抛异常</li>
     * </ol>
     */
    private Resolved resolveModel(String model) {
        String input = (model == null || model.isBlank()) ? multimodal.getDefaultModel() : model;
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
        if (cfg.getApiKey() == null || cfg.getApiKey().isBlank()) {
            throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, String.format(
                    "provider '%s' 没有配置 API key(app.models.%s.api-key),厂商会直接拒绝(401)。"
                            + "请设置对应的环境变量后重试;或者用 ?model= 换一个已配好 key 的多模态模型"
                            + "(支持图片的 provider:%s)",
                    r.provider(), r.provider(), multimodal.getVisionProviders()));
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

    /**
     * 组装 Prompt:一条系统角色 + 一条带图的用户消息。
     *
     * <p><b>系统角色复用全局默认</b>({@link ChatClientConfig#composeSystem}):
     * 输出格式规则是跟前端渲染器对着写的,多模态回答同样走同一套渲染器,
     * 用同一份 prompt 才不会出现「同一个项目两种排版」。
     */
    private Prompt buildPrompt(ChatModel chatModel, Resolved r, String message, String system,
                               Media media, Double temperature, Integer maxTokens) {
        UserMessage.Builder user = UserMessage.builder().text(message);
        if (media != null) {
            user.media(List.of(media));
        }
        return new Prompt(List.of(
                new SystemMessage(ChatClientConfig.composeSystem(system)),
                user.build()),
                mergeOptions(chatModel, temperature, maxTokens));
    }

    /**
     * 在模型默认选项基础上叠加本次请求指定的采样参数。
     *
     * <p><b>不能 new 一个空的 ChatOptions 塞进去</b>:那样 model / max_tokens / api-key
     * 全丢,请求直接废掉。必须从模型自己的默认选项 mutate 一份再改
     * (和 {@code /v3/ai/**} 的做法一致)。
     *
     * <p>⚠️ 教程里写的 {@code userMessage.metadata().put("temperature", 0.7)} 是<b>无效</b>的:
     * Spring AI 的请求参数只从 {@code Prompt} 的 {@code ChatOptions} 里读,
     * 消息 metadata 里放 temperature 不会生效。这里走正规途径。
     */
    private org.springframework.ai.chat.prompt.ChatOptions mergeOptions(ChatModel chatModel,
                                                                      Double temperature, Integer maxTokens) {
        var builder = chatModel.getOptions().mutate();
        if (temperature != null) {
            builder.temperature(temperature);
        }
        if (maxTokens != null) {
            builder.maxTokens(maxTokens);
        }
        return builder.build();
    }

    /** 日志里描述图片来源 */
    private static String describe(String requested, Media media) {
        if (requested == null || requested.isBlank()) {
            return "内置示例图";
        }
        Object data = media.getData();
        if (data instanceof byte[] bytes) {
            return requested + "(" + bytes.length + " 字节,base64 发送)";
        }
        return requested + "(" + data + ")";
    }

    /** 日志里 message 太长容易刷屏,32 字符截断 */
    private static String abbr(String s) {
        if (s == null) return "";
        return s.length() <= 32 ? s : s.substring(0, 32) + "...";
    }
}
