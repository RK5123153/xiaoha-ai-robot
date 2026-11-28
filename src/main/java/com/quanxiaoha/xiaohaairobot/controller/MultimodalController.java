package com.quanxiaoha.xiaohaairobot.controller;

import com.quanxiaoha.xiaohaairobot.config.ChatClientConfig;
import com.quanxiaoha.xiaohaairobot.config.SseProperties;
import com.quanxiaoha.xiaohaairobot.config.ChatModelRouter;
import com.quanxiaoha.xiaohaairobot.config.ChatModelRouter.Resolved;
import com.quanxiaoha.xiaohaairobot.config.ChatRetryProperties;
import com.quanxiaoha.xiaohaairobot.config.MultimodalModelResolver;
import com.quanxiaoha.xiaohaairobot.config.MultimodalProperties;
import com.quanxiaoha.xiaohaairobot.support.ChatContentSupport;
import com.quanxiaoha.xiaohaairobot.support.MediaSupport;
import com.quanxiaoha.xiaohaairobot.support.PromptOptionsSupport;
import com.quanxiaoha.xiaohaairobot.support.SseChatSupport;
import com.quanxiaoha.xiaohaairobot.support.StreamAnswerLogger;
import com.quanxiaoha.xiaohaairobot.support.LogSupport;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.annotation.Resource;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.ai.chat.messages.SystemMessage;
import org.springframework.ai.chat.messages.UserMessage;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.prompt.Prompt;
import org.springframework.ai.content.Media;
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
 * <p>图片传给模型的方式:本地 / 上传文件读成字节 → base64 {@code data:image/png;base64,...};网络图片 URL 原样放进 {@code image_url.url},由厂商自己去拉。
 * ⚠️ 纯文本模型(deepseek 等)收到 {@code image_url} 会直接报错,所以默认走 {@code app.multimodal.default-model},并用 {@code app.multimodal.vision-providers} 白名单做前置校验。
 * <p>本路径无状态(不接 {@code ChatMemory}):记忆里只存文本,图片存不进去,下一轮模型看不见那张图,上下文对不上。
 */
@RestController
@RequestMapping("/v9/ai")
@Tag(name = "对话 · 多模态(看图说话)", description = "/v9/ai/** —— 带图片提问,让多模态模型识别 / 描述图片内容")
public class MultimodalController {

    /** SSE 超时配置(app.sse.timeout-ms) */
    @Resource
    private SseProperties sseProps;

    /** 重试配置(app.chat-retry.*)—— 厂商挂起这一轮时自动重试 */
    @Resource
    private ChatRetryProperties retryProps;

    private static final Logger log = LoggerFactory.getLogger(MultimodalController.class);

    /** 模型路由:把 {@code ?model=} 解析成 (provider, 模型 ID) */
    @Resource
    private ChatModelRouter router;

    /** 多模态模型解析:校验 + 兜底(规则在它那儿,有单测兜着) */
    @Resource
    private MultimodalModelResolver modelResolver;

    /** 多模态配置(app.multimodal.*):默认模型、默认图片、支持图片的 provider 白名单 */
    @Resource
    private MultimodalProperties multimodal;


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
                r.provider(), r.model(), describe(image, media), LogSupport.abbr(message));

        Prompt prompt = buildPrompt(chatModel, r, message, system, media, temperature, maxTokens);
        return SseChatSupport.stream(chatModel, prompt, sseProps.getTimeoutMs(),
                retryProps.getPauseTurnAttempts(),
                // 本路径无状态,没有记忆要写回
                answer -> { },
                (reason, attempts) -> log.warn("[v9-stream] 没有正文输出,finishReason={} → {}",
                        reason, ChatContentSupport.emptyAnswerTip(reason, attempts)));
    }

    /**
     * 流式对话:<b>上传</b>图片(而不是给个路径)—— 浏览器的 {@code EventSource} 只支持 GET,
     * 发不了 multipart,前端要用 {@code fetch} + FormData 再用 ReadableStream 读 SSE。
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
                r.provider(), r.model(), file.getOriginalFilename(), file.getSize(), LogSupport.abbr(message));

        Prompt prompt = buildPrompt(chatModel, r, message, system, media, temperature, maxTokens);
        return SseChatSupport.stream(chatModel, prompt, sseProps.getTimeoutMs(),
                retryProps.getPauseTurnAttempts(),
                answer -> { },
                (reason, attempts) -> log.warn("[v9-upload] 没有正文输出,finishReason={} → {}",
                        reason, ChatContentSupport.emptyAnswerTip(reason, attempts)));
    }

    // ────────────────────────── 同步 ──────────────────────────

    /**
     * 同步对话:带图片提问,一次性返回结果(OpenAI 兼容协议下同步调用同样可用)。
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
                r.provider(), r.model(), describe(image, media), LogSupport.abbr(message));

        ChatResponse response = chatModel.call(buildPrompt(chatModel, r, message, system, media, temperature, maxTokens));
        StreamAnswerLogger.logComplete(response);
        String answer = ChatContentSupport.requireAnswer(response);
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
     * <p>不翻译前端只会看到 500 + 一句 Java 异常栈,而这里的原因(类型不对 / 太大)都是调用方能自己改的。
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
     * 解析并校验模型 —— 规则在 {@link MultimodalModelResolver} 里(有单测兜着)。
     *
     * <p>⚠️ 兜底规则:显式指定的模型不兜底(点名却没 key 就明确报错让人去配 key),默认模型才兜底(白名单里往往还有另一个能用的)。
     */
    private Resolved resolveModel(String model) {
        return modelResolver.resolve(model);
    }

    /**
     * 组装 Prompt:一条系统角色 + 一条带图的用户消息(系统角色复用全局默认
     * {@link ChatClientConfig#composeSystem},输出格式规则是跟前端渲染器对着写的)。
     */
    private Prompt buildPrompt(ChatModel chatModel, Resolved r, String message, String system,
                               Media media, Double temperature, Integer maxTokens) {
        UserMessage.Builder user = UserMessage.builder().text(message);
        if (media != null) {
            user.media(List.of(media));
        }
        return new Prompt(List.of(
                // 全局提示词 + 多模态专属的任务说明(见 ChatClientConfig.MULTIMODAL_HINT 的注释:
                // 不加这段,模型会把「描述这张图」理解成「写一段生图提示词」)
                new SystemMessage(ChatClientConfig.composeSystem(system)
                        + "\n\n" + ChatClientConfig.MULTIMODAL_HINT),
                user.build()),
                mergeOptions(chatModel, r, temperature, maxTokens));
    }

    /**
     * 在模型默认选项基础上叠加本次请求指定的采样参数。
     *
     * <p>⚠️ 不能 new 一个空的 ChatOptions 塞进去(model / max_tokens / api-key 全丢,请求直接废掉),必须从模型默认选项 mutate 一份;
     * 消息 metadata 里放 temperature 是无效的 —— 请求参数只从 Prompt 的 ChatOptions 读。
     */
    private org.springframework.ai.chat.prompt.ChatOptions mergeOptions(ChatModel chatModel, Resolved r,
                                                                      Double temperature, Integer maxTokens) {
        // 与 /v3/ai/** 共用同一份实现 —— 以前这里漏了「思考预算校验」,同一个坑只堵了一条路径。
        return PromptOptionsSupport.merge(chatModel, router.thinkingBudgetOf(r.provider()),
                temperature, maxTokens);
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

}
