package com.quanxiaoha.xiaohaairobot.controller;

import com.quanxiaoha.xiaohaairobot.config.ProviderSupport;
import com.quanxiaoha.xiaohaairobot.config.VideoClient;
import com.quanxiaoha.xiaohaairobot.config.VideoProperties;
import com.quanxiaoha.xiaohaairobot.support.GeneratedMediaStore;
import com.quanxiaoha.xiaohaairobot.support.GeneratedMediaStore.Kind;
import com.quanxiaoha.xiaohaairobot.support.JsonSupport;
import com.quanxiaoha.xiaohaairobot.support.MediaSupport;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.annotation.Resource;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.ai.content.Media;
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
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import java.io.IOException;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * 图生视频 —— 给一张静态图 + 一段提示词,生成一段视频(让画面动起来)。
 *
 * <p><b>用的什么模型</b>:MiniMax 的 {@code I2V-01}(原生视频接口,非 OpenAI 兼容)。
 *
 * <p><b>为什么是「两段式」而不是一个长请求</b>:
 * 视频生成很慢(实测 5 秒的片子要 <b>154~270 秒</b>),厂商的接口本身就是
 * 「提交拿 task_id → 轮询状态」两段式。教程版把这两步塞在一个 HTTP 请求里
 * (同步等 10 分钟),那会出三个问题:
 * <ol>
 *   <li>网关 / 浏览器 / 客户端超时(nginx 默认 60 秒)—— 请求直接断掉</li>
 *   <li>服务器的线程被占住 10 分钟</li>
 *   <li>前端只能转圈,不知道成没成、还要不要等</li>
 * </ol>
 * 所以本项目也做成两段式:
 * <ul>
 *   <li>{@code POST /v12/ai/text2video} —— 提交任务,<b>立刻</b>返回 task_id</li>
 *   <li>{@code GET /v12/ai/task/{taskId}} —— 查状态;出结果时顺带下载落盘,返回本地链接</li>
 *   <li>{@code GET /v12/ai/text2video/stream} —— 不想自己轮询的话,用这个:
 *       服务端提交 + 轮询 + 用 SSE 把进度推给前端,一条龙</li>
 * </ul>
 *
 * <p><b>视频会落盘</b>:厂商给的下载地址是 OSS 签名链接,<b>只有 24 小时有效期</b>,
 * 直接返回给前端第二天就全 404 了。所以出结果时立刻下载到本地
 * ({@code app.media.storage-path}/video),对外给 {@code /v12/ai/file/xxx.mp4}。
 *
 * <p><b>⚠️ SSE 事件协议和其它路径不同</b>:聊天路径的 {@code event: message} 装的是
 * 「文本分片」,本路径是「任务流」,装的是结构化对象。所以这里用
 * {@code event: progress} / {@code event: result} / {@code event: error},
 * <b>不</b>复用 {@code message} —— 否则前端同一个 handler 会收到两种载荷。
 * (data 用 Jackson 序列化,不再手拼字符串:手拼版不转义控制字符,
 * 上游的失败原因里只要有个换行,SSE data 就会被拆成多行、前端 JSON.parse 直接炸。)
 *
 * <p><b>接口</b>:
 * <ul>
 *   <li>{@code POST /v12/ai/text2video} —— 提交任务(JSON body: prompt + image)</li>
 *   <li>{@code GET /v12/ai/text2video} —— 提交任务(query 参数版)</li>
 *   <li>{@code GET /v12/ai/text2video/stream} —— 提交 + 轮询 + SSE 推进度</li>
 *   <li>{@code GET /v12/ai/task/{taskId}} —— 查任务状态(多 provider 时要带 {@code ?provider=})</li>
 *   <li>{@code GET /v12/ai/file/{name}} —— 播放 / 下载本地视频</li>
 * </ul>
 */
@RestController
@RequestMapping("/v12/ai")
@Tag(name = "视频 · 图生视频", description = "/v12/ai/** —— 一张静态图 + 提示词,生成动态视频(MiniMax I2V)")
public class Text2VideoController {

    private static final Logger log = LoggerFactory.getLogger(Text2VideoController.class);

    /** 视频配置(app.video.*) */
    @Resource
    private VideoProperties videoProps;

    /** 视频接口客户端(MiniMax 原生协议) */
    @Resource
    private VideoClient videoClient;

    /** provider 守门人(统一做「配了没 / 支不支持 / 配 key 了没」检查) */
    @Resource
    private ProviderSupport providerSupport;

    /** 生成产物落盘仓库(图 / 音频 / 视频共用一个) */
    @Resource
    private GeneratedMediaStore mediaStore;

    /** 轮询用的线程池(有界;长任务不能占死业务线程) */
    @Resource
    private org.springframework.core.task.TaskExecutor videoPollExecutor;

    // ────────────────────────── 提交任务 ──────────────────────────

    /**
     * 提交图生视频任务(GET)。
     *
     * @param prompt  要动的动作(比如「一个小姐姐在跳舞」)
     * @param image   首帧图:URL / classpath / 文件名简写 / 本地路径;留空 = 用内置示例图
     * @param provider 用哪个 provider 的视频模型
     * @param duration 时长(秒)
     * @param resolution 分辨率(720P / 1080P)
     */
    @GetMapping("/text2video")
    public Map<String, Object> text2video(
            @RequestParam(value = "prompt") String prompt,
            @RequestParam(value = "image", defaultValue = "") String image,
            @RequestParam(value = "provider", defaultValue = "") String provider,
            @RequestParam(value = "duration", required = false) Integer duration,
            @RequestParam(value = "resolution", defaultValue = "") String resolution) {
        return submit(prompt, image, provider, duration, resolution);
    }

    /**
     * 提交图生视频任务(POST,提示词和图片放 body)。
     *
     * <p>长提示词塞 URL 会很难看,也会撞网关的 URL 长度限制。
     */
    @PostMapping("/text2video")
    public Map<String, Object> text2videoPost(@RequestBody Text2VideoRequest request) {
        // 空校验统一放在 submit 里(GET / POST 两个入口共用,避免写两遍)
        return submit(request == null ? null : request.prompt(),
                request == null ? null : request.image(),
                request == null ? null : request.provider(),
                request == null ? null : request.duration(),
                request == null ? null : request.resolution());
    }

    /** POST 请求体 */
    public record Text2VideoRequest(String prompt, String image, String provider,
                                    Integer duration, String resolution) {
    }

    // ────────────────────────── 提交 + 轮询(SSE)──────────────────────────

    /**
     * 提交任务 + 服务端轮询 + SSE 推进度 —— 前端不用自己轮询。
     *
     * <p>事件协议(和其它路径刻意不同,见类注释):
     * <ul>
     *   <li>{@code event: progress} —— 进度(Preparing / Queueing / Processing)</li>
     *   <li>{@code event: result} —— 完成了,data 里是 {@code {taskId,status,url,width,height}}</li>
     *   <li>{@code event: error} —— 失败或超时</li>
     * </ul>
     *
     * <p>注意这条流会持续好几分钟(视频生成本来就慢),所以超时给得比普通对话长。
     */
    @GetMapping(value = "/text2video/stream", produces = MediaType.TEXT_EVENT_STREAM_VALUE)
    public SseEmitter text2videoStream(
            @RequestParam(value = "prompt") String prompt,
            @RequestParam(value = "image", defaultValue = "") String image,
            @RequestParam(value = "provider", defaultValue = "") String provider,
            @RequestParam(value = "duration", required = false) Integer duration,
            @RequestParam(value = "resolution", defaultValue = "") String resolution) {
        String providerName = resolveProvider(provider);
        String imageRef = (image == null || image.isBlank()) ? videoProps.getDefaultImage() : image;
        Media media = resolveMedia(imageRef);

        // 先提交,提交失败就直接报错(别占着 SSE 连接)
        String taskId = submitTask(providerName, prompt, media, duration, resolution);

        SseEmitter emitter = new SseEmitter(Math.max(videoProps.getMaxPollSeconds() + 60, 120) * 1000L);
        // 客户端断开时置位 → 轮询循环能提前退出,不会白等 15 分钟
        AtomicBoolean closed = new AtomicBoolean(false);
        emitter.onCompletion(() -> closed.set(true));
        emitter.onTimeout(() -> closed.set(true));
        emitter.onError(e -> closed.set(true));

        // 用有界线程池,不要 new Thread —— 否则并发几路就多几个裸线程,
        // 而且客户端断开后线程还会空转到超时。
        try {
            CompletableFuture.runAsync(() -> follow(providerName, taskId, emitter, closed), videoPollExecutor);
        }
        catch (RejectedExecutionException e) {
            // 池子满了(队列有界)—— 立刻告诉调用方「忙」,别让它干等
            log.warn("[v12] 视频轮询队列已满,拒绝任务 taskId={}", taskId);
            send(emitter, "error", Map.of("taskId", taskId, "error", "当前视频生成任务排队太多,请稍后再试"));
            emitter.complete();
        }
        return emitter;
    }

    // ────────────────────────── 查任务 ──────────────────────────

    /**
     * 查任务状态;已经出结果的话,顺手把视频下载落盘,返回本地链接。
     *
     * @param taskId   任务 ID
     * @param provider 用哪个 provider 查(提交时用了非默认 provider 就必须带上)
     */
    @GetMapping("/task/{taskId}")
    public Map<String, Object> task(@PathVariable String taskId,
                                    @RequestParam(value = "provider", defaultValue = "") String provider) {
        String providerName = resolveProvider(provider);
        VideoClient.VideoTask task = query(providerName, taskId);

        Map<String, Object> out = new LinkedHashMap<>();
        out.put("taskId", task.taskId());
        out.put("status", task.status());
        out.put("width", task.width());
        out.put("height", task.height());
        if (task.success()) {
            out.put("url", finalize(providerName, task));
        }
        else if (task.finished()) {
            out.put("error", "视频生成失败:" + task.statusMsg());
        }
        return out;
    }

    // ────────────────────────── 播放本地视频 ──────────────────────────

    /**
     * 播放 / 下载已生成的视频。
     *
     * <p>文件名只允许字母数字和 {@code . _ -}(在 {@code GeneratedMediaStore} 里校验),
     * 挡掉路径穿越。
     */
    @GetMapping("/file/{name}")
    public ResponseEntity<org.springframework.core.io.Resource> file(@PathVariable String name) {
        org.springframework.core.io.Resource resource = mediaStore.load(Kind.VIDEO, name);
        if (resource == null) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, "视频不存在:" + name);
        }
        return ResponseEntity.ok()
                .contentType(MediaType.parseMediaType("video/mp4"))
                .cacheControl(CacheControl.maxAge(Duration.ofDays(30)).cachePublic())
                .body(resource);
    }

    // ────────────────────────── 内部方法 ──────────────────────────

    /** 提交任务并返回结果(给 GET / POST 用) */
    private Map<String, Object> submit(String prompt, String imageParam, String providerParam,
                                       Integer duration, String resolution) {
        String providerName = resolveProvider(providerParam);
        String imageRef = (imageParam == null || imageParam.isBlank()) ? videoProps.getDefaultImage() : imageParam;
        Media media = resolveMedia(imageRef);
        String taskId = submitTask(providerName, prompt, media, duration, resolution);

        Map<String, Object> out = new LinkedHashMap<>();
        out.put("taskId", taskId);
        out.put("status", "Submitted");
        out.put("provider", providerName);
        out.put("tip", "视频生成需要几分钟,拿 taskId 轮询 GET /v12/ai/task/{taskId}"
                + "(提交时用了非默认 provider 的话要带 ?provider=);"
                + "或者直接用 GET /v12/ai/text2video/stream 让服务端推给你");
        return out;
    }

    /** 真正提交(校验 + 调客户端) */
    private String submitTask(String providerName, String prompt, Media media,
                              Integer duration, String resolution) {
        if (prompt == null || prompt.isBlank()) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "prompt 不能为空");
        }
        providerSupport.requireCapability(providerName, "视频生成");
        providerSupport.requireApiKey(providerName);
        try {
            return videoClient.submit(providerName, prompt, MediaSupport.toDataUrl(media), duration, resolution);
        }
        catch (VideoClient.VideoException e) {
            throw new ResponseStatusException(HttpStatus.BAD_GATEWAY, e.getMessage(), e);
        }
    }

    /** 查状态 */
    private VideoClient.VideoTask query(String providerName, String taskId) {
        try {
            return videoClient.query(providerName, taskId);
        }
        catch (VideoClient.VideoException e) {
            throw new ResponseStatusException(HttpStatus.BAD_GATEWAY, e.getMessage(), e);
        }
    }

    /**
     * 任务成功 → 下载视频落盘 → 返回本地链接。
     *
     * <p>厂商的下载地址是 24 小时过期的签名链接,必须立刻下载。
     */
    private String finalize(String providerName, VideoClient.VideoTask task) {
        try {
            String downloadUrl = videoClient.downloadUrl(providerName, task.fileId());
            String name = mediaStore.downloadAndSave(Kind.VIDEO, downloadUrl, null);
            if (name == null) {
                // 下载失败(厂商链接还在,只是没存下来)—— 把厂商链接给出去,别让用户干等
                return downloadUrl;
            }
            return "/v12/ai/file/" + name;
        }
        catch (VideoClient.VideoException e) {
            throw new ResponseStatusException(HttpStatus.BAD_GATEWAY, e.getMessage(), e);
        }
    }

    /**
     * SSE 轮询:每隔几秒问一次厂商,把状态推给前端,出结果了下载落盘再推链接。
     */
    private void follow(String providerName, String taskId, SseEmitter emitter, AtomicBoolean closed) {
        long deadline = System.currentTimeMillis() + videoProps.getMaxPollSeconds() * 1000L;
        try {
            while (System.currentTimeMillis() < deadline) {
                // 客户端已经断开 → 立刻收工,别继续占着厂商资源空转
                if (closed.get()) {
                    return;
                }
                VideoClient.VideoTask task = query(providerName, taskId);
                if (task.success()) {
                    Map<String, Object> payload = new LinkedHashMap<>();
                    payload.put("taskId", task.taskId());
                    payload.put("status", task.status());
                    payload.put("url", finalize(providerName, task));
                    payload.put("width", task.width());
                    payload.put("height", task.height());
                    send(emitter, "result", payload);
                    emitter.complete();
                    return;
                }
                if (task.finished()) {
                    send(emitter, "error", Map.of("taskId", task.taskId(),
                            "error", "视频生成失败:" + task.statusMsg()));
                    emitter.complete();
                    return;
                }
                send(emitter, "progress", Map.of("taskId", task.taskId(), "status", task.status()));
                Thread.sleep(videoProps.getPollIntervalSeconds() * 1000L);
            }
            send(emitter, "error", Map.of("taskId", taskId,
                    "error", "等待超时(" + videoProps.getMaxPollSeconds() + "秒),任务可能还在跑"));
            emitter.complete();
        }
        catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            emitter.complete();
        }
        catch (RuntimeException e) {
            log.warn("[v12] 轮询失败 taskId={}: {}", taskId, e.getMessage());
            try {
                // 还没发过 error 事件的话补一个 —— 否则前端只看到连接断开,不知道发生了什么
                if (!closed.get()) {
                    send(emitter, "error", Map.of("taskId", taskId, "error", String.valueOf(e.getMessage())));
                }
                emitter.completeWithError(e);
            }
            catch (RuntimeException ignored) {
                // 客户端已断开
            }
        }
    }

    /**
     * 发一个 SSE 事件(data 用 Jackson 序列化)。
     *
     * <p>⚠️ 不要手拼 JSON:手拼版不转义控制字符,上游的失败原因里只要有个换行,
     * SSE data 就会被 Spring 拆成多个 data 行,前端 JSON.parse 直接失败。
     *
     * <p>发送失败(客户端已断开)不往外抛 —— 那不是业务错误,只记日志。
     *
     * @return true = 发出去了;false = 客户端已经不在了
     */
    private boolean send(SseEmitter emitter, String event, Map<String, Object> payload) {
        try {
            emitter.send(SseEmitter.event().name(event).data(JsonSupport.toJson(payload)));
            return true;
        }
        catch (IOException | IllegalStateException e) {
            // IOException = 客户端断开;IllegalStateException = emitter 已经 complete 了
            log.debug("[v12] SSE 事件发送失败(event={}): {}", event, e.getMessage());
            return false;
        }
    }

    /** 解析 provider */
    private String resolveProvider(String providerParam) {
        return (providerParam == null || providerParam.isBlank()) ? videoProps.getDefaultProvider() : providerParam;
    }

    /** 解析首帧图 */
    private Media resolveMedia(String imageRef) {
        try {
            return MediaSupport.fromReference(imageRef);
        }
        catch (IllegalArgumentException e) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, e.getMessage(), e);
        }
    }
}
