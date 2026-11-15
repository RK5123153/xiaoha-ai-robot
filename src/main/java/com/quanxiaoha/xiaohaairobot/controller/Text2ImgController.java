package com.quanxiaoha.xiaohaairobot.controller;

import com.quanxiaoha.xiaohaairobot.config.ImageModelRegistry;
import com.quanxiaoha.xiaohaairobot.config.ModelCatalogProperties;
import com.quanxiaoha.xiaohaairobot.support.GeneratedImageStore;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.annotation.Resource;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.ai.image.Image;
import org.springframework.ai.image.ImageGeneration;
import org.springframework.ai.image.ImagePrompt;
import org.springframework.ai.image.ImageResponse;
import org.springframework.ai.openai.OpenAiImageModel;
import org.springframework.ai.openai.OpenAiImageOptions;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.CacheControl;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;

import java.time.Duration;
import java.util.Base64;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 文生图 —— 根据一段提示词生成图片。
 *
 * <p><b>用的什么模型</b>:MiniMax 的 {@code MiniMax-H3-Image}(OpenAI 兼容协议)。
 * <b>不需要引厂商 SDK</b> —— MiniMax 的图片生成端点
 * ({@code POST {base-url}/images/generations})请求体/响应体都是标准 OpenAI 图片格式,
 * 所以直接用 Spring AI 的 {@link OpenAiImageModel} 就行,和聊天模型一样是「配 yml 即用」。
 *
 * <p><b>和教程版的三个差别</b>:
 * <ol>
 *   <li><b>不引 dashscope-sdk-java</b>:MiniMax 的图片接口本来就是 OpenAI 兼容的,
 *       用 Spring AI 自带的 {@code OpenAiImageModel} 更省事(少一个依赖、少一层协议转换)</li>
 *   <li><b>返回的是「我们的链接」而不是厂商的临时链接</b>:厂商给的是 OSS 签名链接,
 *       实测<b>只有 24 小时有效期</b>,直接返回给前端,第二天图就全裂了。
 *       这里生成后立刻下载落盘,对前端暴露 {@code /v10/ai/image/xxx.jpg}</li>
 *   <li><b>返回结构化 JSON</b>而不是裸的厂商响应:教程版直接把厂商 JSON 甩给前端,
 *       前端得自己从几百个字段里刨出图片链接</li>
 * </ol>
 *
 * <p><b>接口</b>:
 * <ul>
 *   <li>{@code GET /v10/ai/text2img?prompt=...} —— 文生图(GET 方便浏览器直接试)</li>
 *   <li>{@code POST /v10/ai/text2img} —— 同上,但提示词放 JSON body(长提示词别塞 URL)</li>
 *   <li>{@code GET /v10/ai/image/{name}} —— 读取本地保存的生成图</li>
 * </ul>
 *
 * <p>调用示例:
 * <pre>
 *   # 简单一句
 *   http://localhost:8080/v10/ai/text2img?prompt=一只戴着帽子的柴犬
 *   # 换分辨率 / 换模型 / 换 provider
 *   http://localhost:8080/v10/ai/text2img?prompt=...&size=1536x1024&model=h3-image-fast
 *   # 只返回厂商临时链接,不落盘
 *   http://localhost:8080/v10/ai/text2img?prompt=...&persist=false
 * </pre>
 */
@RestController
@RequestMapping("/v10/ai")
@Tag(name = "对话 · 文生图", description = "/v10/ai/** —— 根据提示词生成图片(MiniMax MiniMax-H3-Image)")
public class Text2ImgController {

    private static final Logger log = LoggerFactory.getLogger(Text2ImgController.class);

    /** 图片模型注册表(按 provider 取图片生成模型) */
    @Resource
    private ImageModelRegistry imageRegistry;

    /** 模型目录(查 provider 有没有配 key) */
    @Resource
    private ModelCatalogProperties catalog;

    /** 本地生成图仓库(下载落盘 + 读取) */
    @Resource
    private GeneratedImageStore imageStore;

    /** 默认用哪个 provider 的图片模型 */
    @Value("${app.image-generation.default-provider:minimax}")
    private String defaultProvider;

    /**
     * 是否把生成的图下载到本地保存。
     *
     * <p>关掉的话只返回厂商的临时链接(24 小时后失效)。
     */
    @Value("${app.image-generation.persist:true}")
    private boolean persistByDefault;

    // ────────────────────────── 文生图 ──────────────────────────

    /**
     * 文生图(GET)。
     *
     * @param prompt  提示词(必填)
     * @param provider 用哪个 provider 的图片模型(默认 {@code app.image-generation.default-provider})
     * @param model   图片模型:别名 / 完整模型 ID(默认取 provider 配置里的)
     * @param size    分辨率「宽x高」(默认取 provider 配置里的)
     * @param n       生成张数(默认取 provider 配置里的)
     * @param persist 是否落盘保存(false = 只返回厂商临时链接)
     */
    @GetMapping("/text2img")
    public Map<String, Object> text2img(
            @RequestParam(value = "prompt") String prompt,
            @RequestParam(value = "provider", defaultValue = "") String provider,
            @RequestParam(value = "model", defaultValue = "") String model,
            @RequestParam(value = "size", defaultValue = "") String size,
            @RequestParam(value = "n", required = false) Integer n,
            @RequestParam(value = "persist", required = false) Boolean persist) {
        return generate(prompt, provider, model, size, n, persist);
    }

    /**
     * 文生图(POST,提示词放 body)。
     *
     * <p>长提示词(带权重语法、换行、逗号分隔的负面词)塞进 URL 会很难看,
     * 也会撞上网关的 URL 长度限制,这种场景用这个接口。
     */
    @PostMapping("/text2img")
    public Map<String, Object> text2imgPost(@RequestBody Text2ImgRequest request) {
        if (request == null || request.prompt() == null || request.prompt().isBlank()) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "prompt 不能为空");
        }
        return generate(request.prompt(), request.provider(), request.model(),
                request.size(), request.n(), request.persist());
    }

    /** POST 请求体 */
    public record Text2ImgRequest(String prompt, String provider, String model,
                                   String size, Integer n, Boolean persist) {
    }

    // ────────────────────────── 读取生成图 ──────────────────────────

    /**
     * 读取本地保存的生成图。
     *
     * <p>文件名只允许字母数字和 {@code . _ -}(在 {@code GeneratedImageStore} 里校验),
     * 挡掉路径穿越。
     */
    @GetMapping("/image/{name}")
    public ResponseEntity<org.springframework.core.io.Resource> image(@PathVariable String name) {
        org.springframework.core.io.Resource resource = imageStore.load(name);
        if (resource == null) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, "生成图不存在:" + name);
        }
        return ResponseEntity.ok()
                .contentType(mediaTypeOf(name))
                // 生成图内容不变,可以让浏览器缓存住
                .cacheControl(CacheControl.maxAge(Duration.ofDays(30)).cachePublic())
                .body(resource);
    }

    private static MediaType mediaTypeOf(String name) {
        String lower = name.toLowerCase();
        if (lower.endsWith(".png")) {
            return MediaType.IMAGE_PNG;
        }
        if (lower.endsWith(".webp")) {
            return MediaType.parseMediaType("image/webp");
        }
        if (lower.endsWith(".gif")) {
            return MediaType.IMAGE_GIF;
        }
        return MediaType.IMAGE_JPEG;
    }

    // ────────────────────────── 内部方法 ──────────────────────────

    /** 生成流程:解析模型 → 调模型 → 下载落盘 → 组装返回值 */
    private Map<String, Object> generate(String prompt, String providerParam, String modelParam,
                                         String sizeParam, Integer nParam, Boolean persistParam) {
        if (prompt == null || prompt.isBlank()) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "prompt 不能为空");
        }

        String providerName = (providerParam == null || providerParam.isBlank()) ? defaultProvider : providerParam;
        if (!imageRegistry.supports(providerName)) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, String.format(
                    "provider '%s' 没有配置图片生成(app.models.%s.image)。"
                            + "当前支持图片生成的 provider:%s",
                    providerName, providerName, supportedProviders()));
        }

        ModelCatalogProperties.ProviderConfig cfg = catalog.getModels().get(providerName);
        if (cfg == null || cfg.getApiKey() == null || cfg.getApiKey().isBlank()) {
            throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE,
                    "provider '" + providerName + "' 没有配置 API key(app.models." + providerName + ".api-key),"
                            + "厂商会直接拒绝(401)");
        }

        String modelId = imageRegistry.resolveModelId(providerName, modelParam);
        OpenAiImageModel imageModel = imageRegistry.getOrBuild(providerName, modelId);
        if (imageModel == null) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST,
                    "图片模型 '" + modelId + "' 没有在 provider '" + providerName + "' 下注册");
        }

        ModelCatalogProperties.ImageConfig imgCfg = imageRegistry.imageConfigOf(providerName);
        String size = (sizeParam == null || sizeParam.isBlank()) ? imgCfg.getSize() : sizeParam;
        Integer n = (nParam != null) ? nParam : imgCfg.getN();
        boolean persist = (persistParam != null) ? persistParam : persistByDefault;

        // 本次请求的选项 = 模型默认选项 + 本次覆盖。
        // ⚠️ 必须 from(默认选项) 再改:new 一个空 options 会把 apiKey / baseUrl / model 全丢掉,
        //    请求直接废掉(和 /v3/ai/** 的 mergeOptions 同一个道理)。
        OpenAiImageOptions.Builder optionsBuilder = OpenAiImageOptions.builder()
                .from(imageModel.getOptions());
        if (size != null && !size.isBlank()) {
            optionsBuilder.size(size);
        }
        if (n != null) {
            optionsBuilder.n(n);
        }
        OpenAiImageOptions options = optionsBuilder.build();

        log.info("[v10] 文生图 provider={} model={} size={} n={} persist={} prompt='{}'",
                providerName, modelId, size, n, persist, abbr(prompt));

        ImageResponse response;
        try {
            response = imageModel.call(new ImagePrompt(prompt, options));
        }
        catch (RuntimeException e) {
            // 厂商参数报错(比如尺寸太小)在这里抛 —— 翻译成人话,别把 SDK 异常栈甩给前端
            throw new ResponseStatusException(HttpStatus.BAD_GATEWAY,
                    "图片生成失败:" + e.getMessage(), e);
        }

        List<ImageGeneration> generations = response.getResults();
        if (generations == null || generations.isEmpty()) {
            throw new ResponseStatusException(HttpStatus.BAD_GATEWAY, "图片生成失败:模型没有返回任何图片");
        }

        List<Map<String, Object>> images = new ArrayList<>(generations.size());
        String revisedPrompt = null;
        for (ImageGeneration gen : generations) {
            Image image = gen.getOutput();
            String providerUrl = image.getUrl();
            String b64 = image.getB64Json();

            Map<String, Object> item = new LinkedHashMap<>();
            item.put("providerUrl", providerUrl);

            if (persist && b64 != null && !b64.isBlank()) {
                // responseFormat 配成 b64_json 时厂商直接给 base64,不用下载,直接落盘
                String saved = imageStore.save(Base64.getDecoder().decode(b64), "jpg");
                item.put("url", "/v10/ai/image/" + saved);
                item.put("saved", true);
            }
            else if (persist && providerUrl != null && !providerUrl.isBlank()) {
                String saved = imageStore.downloadAndSave(providerUrl, "jpg");
                if (saved != null) {
                    item.put("url", "/v10/ai/image/" + saved);
                    item.put("saved", true);
                }
                else {
                    // 下载失败 → 退而求其次给厂商链接(会过期)
                    item.put("url", providerUrl);
                    item.put("saved", false);
                }
            }
            else {
                item.put("url", providerUrl);
                item.put("saved", false);
            }
            images.add(item);

            if (revisedPrompt == null && gen.getMetadata() instanceof
                    org.springframework.ai.openai.metadata.OpenAiImageGenerationMetadata meta) {
                revisedPrompt = meta.getRevisedPrompt();
            }
        }

        Map<String, Object> result = new LinkedHashMap<>();
        result.put("provider", providerName);
        result.put("model", modelId);
        result.put("prompt", prompt);
        result.put("revisedPrompt", revisedPrompt); // 模型自己改写后的提示词(有信息量)
        result.put("images", images);
        result.put("created", response.getMetadata() instanceof
                org.springframework.ai.openai.metadata.OpenAiImageResponseMetadata meta ? meta.getCreated() : null);
        if (!persist) {
            result.put("tip", "未落盘:返回的是厂商临时链接,24 小时后失效");
        }
        return result;
    }

    /** 当前支持图片生成的 provider 列表(报错时提示用) */
    private List<String> supportedProviders() {
        List<String> names = new ArrayList<>();
        catalog.getModels().forEach((name, cfg) -> {
            if (cfg.getImage() != null) {
                names.add(name);
            }
        });
        return names;
    }

    /** 日志里 prompt 太长容易刷屏,40 字符截断 */
    private static String abbr(String s) {
        if (s == null) {
            return "";
        }
        return s.length() <= 40 ? s : s.substring(0, 40) + "...";
    }
}
