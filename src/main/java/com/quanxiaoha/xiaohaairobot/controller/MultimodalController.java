package com.quanxiaoha.xiaohaairobot.controller;

import com.quanxiaoha.xiaohaairobot.config.ChatClientConfig;
import com.quanxiaoha.xiaohaairobot.config.SseProperties;
import com.quanxiaoha.xiaohaairobot.config.ChatModelRouter;
import com.quanxiaoha.xiaohaairobot.config.ChatModelRouter.Resolved;
import com.quanxiaoha.xiaohaairobot.config.MultimodalModelResolver;
import com.quanxiaoha.xiaohaairobot.config.MultimodalProperties;
import com.quanxiaoha.xiaohaairobot.support.ChatContentSupport;
import com.quanxiaoha.xiaohaairobot.support.MediaSupport;
import com.quanxiaoha.xiaohaairobot.support.PromptOptionsSupport;
import com.quanxiaoha.xiaohaairobot.support.SseChatSupport;
import com.quanxiaoha.xiaohaairobot.support.LogSupport;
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
 * <p><b>为什么必须用支持图片的模型</b>:纯文本模型(deepseek 等)收到 {@code image_url}
 * 会直接报错。所以本接口默认走 {@code app.multimodal.default-model}
 * (默认 minimax:M3 —— 它的 key 已经配好,开箱即用,实测能看图),
 * 并用 {@code app.multimodal.vision-providers} 白名单做前置校验 ——
 * 选错模型时直接给一句人话,而不是把厂商的原始错误甩给前端。
 * <p>⚠️ 白名单里的 provider 如果没配 API key,默认模型会自动切到另一个能用的
 * (见 {@link #resolveModel}),不用为了一个附加功能去申请 key。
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

    /** SSE 超时配置(app.sse.timeout-ms) */
    @Resource
    private SseProperties sseProps;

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
                // 本路径无状态,没有记忆要写回
                answer -> { },
                reason -> log.warn("[v9-stream] 没有正文输出,finishReason={} → {}",
                        reason, ChatContentSupport.emptyAnswerTip(reason)));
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
                r.provider(), r.model(), file.getOriginalFilename(), file.getSize(), LogSupport.abbr(message));

        Prompt prompt = buildPrompt(chatModel, r, message, system, media, temperature, maxTokens);
        return SseChatSupport.stream(chatModel, prompt, sseProps.getTimeoutMs(),
                answer -> { },
                reason -> log.warn("[v9-upload] 没有正文输出,finishReason={} → {}",
                        reason, ChatContentSupport.emptyAnswerTip(reason)));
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
                r.provider(), r.model(), describe(image, media), LogSupport.abbr(message));

        ChatResponse response = chatModel.call(buildPrompt(chatModel, r, message, system, media, temperature, maxTokens));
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
     * 解析并校验模型 —— 规则在 {@link MultimodalModelResolver} 里(有单测兜着)。
     *
     * <p>三道校验,都是为了<b>把厂商的原始错误翻译成人话</b>:
     * <ol>
     *   <li>provider 必须配了 API key —— 否则厂商返回 401,前端看不出是没配 key</li>
     *   <li>provider 必须在多模态白名单里 —— 否则纯文本模型收到图片直接报错</li>
     *   <li>模型 ID 必须在 app.models 里能查到 —— 否则路由直接抛异常</li>
     * </ol>
     *
     * <p>⚠️ <b>兜底规则:显式指定的模型不兜底,默认模型才兜底</b>。
     * 用户点名要某个模型({@code ?model=xxx})却因为没 key 用不了,
     * 那是「你点的菜没这家店」,得明确报错让人去配 key;
     * 而<b>默认</b>模型因为某个 provider 少配了一个 key 就让整个「看图说话」瘫掉,
     * 是很冤的 —— 白名单里往往还有另一个能用的,自动切过去更好。
     */
    private Resolved resolveModel(String model) {
        return modelResolver.resolve(model);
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
     * <p><b>不能 new 一个空的 ChatOptions 塞进去</b>:那样 model / max_tokens / api-key
     * 全丢,请求直接废掉。必须从模型自己的默认选项 mutate 一份再改
     * (和 {@code /v3/ai/**} 的做法一致)。
     *
     * <p>⚠️ 教程里写的 {@code userMessage.metadata().put("temperature", 0.7)} 是<b>无效</b>的:
     * Spring AI 的请求参数只从 {@code Prompt} 的 {@code ChatOptions} 里读,
     * 消息 metadata 里放 temperature 不会生效。这里走正规途径。
     */
    private org.springframework.ai.chat.prompt.ChatOptions mergeOptions(ChatModel chatModel, Resolved r,
                                                                      Double temperature, Integer maxTokens) {
        // 与 /v3/ai/** 共用同一份实现 —— 以前这里漏了「思考预算校验」,
        // 同一个坑在一条路径堵了、在另一条路径没堵。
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
