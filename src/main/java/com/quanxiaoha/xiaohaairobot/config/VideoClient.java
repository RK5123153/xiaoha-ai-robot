package com.quanxiaoha.xiaohaairobot.config;

import com.fasterxml.jackson.databind.JsonNode;
import com.quanxiaoha.xiaohaairobot.config.ModelCatalogProperties.VideoConfig;
import com.quanxiaoha.xiaohaairobot.support.JsonSupport;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.MediaType;
import org.springframework.http.client.JdkClientHttpRequestFactory;
import org.springframework.stereotype.Component;
import org.springframework.web.client.RestClient;

import java.net.http.HttpClient;
import java.time.Duration;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * MiniMax 原生视频接口客户端 —— 图生视频({@code POST /v1/video_generation})。
 *
 * <p><b>为什么是异步的</b>:视频生成要几十秒到几分钟(实测 5 秒的片子 154 秒),
 * 厂商的接口设计成「提交拿 task_id → 轮询状态」两段式。
 * 这不是可以绕开的实现细节 —— <b>让 HTTP 请求一直挂着等视频是错的</b>:
 * 网关 60 秒就断了、服务器的线程被占住、浏览器转圈好几分钟还不知道成没成。
 * 所以本项目的接口也是两段式:提交完立刻返回 task_id,前端拿着 task_id 去查。
 *
 * <p><b>三个接口</b>:
 * <ul>
 *   <li>{@code POST /v1/video_generation} —— 提交任务,返回 {@code task_id}</li>
 *   <li>{@code GET /v1/query/video_generation?task_id=} —— 查状态</li>
 *   <li>{@code GET /v1/files/retrieve?file_id=} —— 换视频文件的下载地址</li>
 * </ul>
 *
 * <p>⚠️ 视频是<b>非 OpenAI 兼容协议</b>，Spring AI 没有对应封装，这儿自己发 HTTP。
 * <p>⚠️ base-url <b>不带 {@code /v1}</b>（路径里已经有了：{@code /v1/video_generation}）——
 *    和文生图那个「要带 /v1」正好相反，别抄错。
 * ⚠️ 下载地址是 OSS <b>签名链接,只有 24 小时有效期</b> —— 必须立刻下载落盘。
 */
@Component
public class VideoClient {

    private static final Logger log = LoggerFactory.getLogger(VideoClient.class);

    private final ModelCatalogProperties props;

    /** key = provider 名 → 按该 provider 配的 RestClient */
    private final Map<String, RestClient> clients = new ConcurrentHashMap<>();

    public VideoClient(ModelCatalogProperties props) {
        this.props = props;
    }

    /**
     * 任务状态。
     *
     * @param taskId  任务 ID
     * @param status  {@code Preparing} / {@code Processing} / {@code Success} / {@code Fail}
     * @param fileId  生成完成后的文件 ID(用来换下载地址)
     * @param width   视频宽
     * @param height  视频高
     */
    public record VideoTask(String taskId, String status, String fileId,
                            int width, int height, String statusMsg) {

        /** 任务是否已经出结果(成功或失败) */
        public boolean finished() {
            return "Success".equalsIgnoreCase(status) || "Fail".equalsIgnoreCase(status);
        }

        public boolean success() {
            return "Success".equalsIgnoreCase(status);
        }
    }

    /**
     * 提交图生视频任务。
     *
     * @param providerName provider 名(配置里要有 video 节点)
     * @param prompt       提示词(要动的动作)
     * @param imageDataUrl 首帧图片:base64 data URL 或网络 URL
     * @param duration     时长(秒,null = 用配置的)
     * @param resolution   分辨率(null = 用配置的)
     * @return task_id
     * @throws VideoException 上游拒绝(模型名错 / 参数不合法 / 没权限)
     */
    public String submit(String providerName, String prompt, String imageDataUrl,
                         Integer duration, String resolution) {
        VideoConfig cfg = videoConfigOf(providerName);
        ModelCatalogProperties.ProviderConfig provider = props.getModels().get(providerName);

        Map<String, Object> payload = new java.util.LinkedHashMap<>();
        payload.put("model", cfg.getModel());
        payload.put("prompt", prompt);
        payload.put("first_frame_image", imageDataUrl);
        Integer useDuration = (duration != null) ? duration : cfg.getDuration();
        if (useDuration != null) {
            payload.put("duration", useDuration);
        }
        String useResolution = (resolution != null) ? resolution : cfg.getResolution();
        if (useResolution != null && !useResolution.isBlank()) {
            payload.put("resolution", useResolution);
        }

        String raw = post(providerName, "/v1/video_generation", payload, provider.getApiKey());
        JsonNode resp = parse(raw);

        // ⚠️ HTTP 200 不代表成功 —— 业务失败在 base_resp.status_code 里
        int code = resp.path("base_resp").path("status_code").asInt(-1);
        if (code != 0) {
            String msg = resp.path("base_resp").path("status_msg").asText("");
            log.warn("[video] 提交失败 statusCode={} msg={} model={}", code, msg, cfg.getModel());
            throw new VideoException("提交视频任务失败(status=" + code + "):" + msg);
        }
        String taskId = resp.path("task_id").asText("");
        if (taskId.isBlank()) {
            throw new VideoException("提交视频任务失败:上游没返回 task_id");
        }
        log.info("[video] 任务已提交 taskId={} model={} duration={} resolution={}",
                taskId, cfg.getModel(), useDuration, useResolution);
        return taskId;
    }

    /**
     * 查任务状态。
     *
     * @param providerName provider 名
     * @param taskId       任务 ID
     */
    public VideoTask query(String providerName, String taskId) {
        ModelCatalogProperties.ProviderConfig provider = props.getModels().get(providerName);
        String raw = get(providerName, "/v1/query/video_generation?task_id=" + taskId, provider.getApiKey());
        JsonNode resp = parse(raw);

        int code = resp.path("base_resp").path("status_code").asInt(-1);
        if (code != 0) {
            String msg = resp.path("base_resp").path("status_msg").asText("");
            // 任务不存在也算一种「查不到」—— 用一个明确的异常表示
            throw new VideoException("查询视频任务失败(status=" + code + "):" + msg);
        }
        return new VideoTask(
                resp.path("task_id").asText(taskId),
                resp.path("status").asText(""),
                resp.path("file_id").asText(""),
                resp.path("video_width").asInt(0),
                resp.path("video_height").asInt(0),
                resp.path("base_resp").path("status_msg").asText(""));
    }

    /**
     * 取视频文件的下载地址。
     *
     * @param fileId 文件 ID(任务成功后才有)
     * @return 带签名的下载链接(24 小时有效)
     */
    public String downloadUrl(String providerName, String fileId) {
        ModelCatalogProperties.ProviderConfig provider = props.getModels().get(providerName);
        String raw = get(providerName, "/v1/files/retrieve?file_id=" + fileId, provider.getApiKey());
        JsonNode resp = parse(raw);
        String url = resp.path("file").path("download_url").asText("");
        if (url.isBlank()) {
            throw new VideoException("取视频下载地址失败:" + resp.toString());
        }
        return url;
    }

    // ────────────────────────── 内部方法 ──────────────────────────

    private VideoConfig videoConfigOf(String providerName) {
        ModelCatalogProperties.ProviderConfig provider = props.getModels().get(providerName);
        VideoConfig cfg = (provider == null) ? null : provider.getVideo();
        if (cfg == null) {
            throw new VideoException("provider '" + providerName + "' 没有配置视频生成(app.models."
                    + providerName + ".video)");
        }
        return cfg;
    }

    private RestClient clientOf(String providerName) {
        return clients.computeIfAbsent(providerName, name -> {
            VideoConfig cfg = videoConfigOf(name);
            // ⚠️ 必须配超时:视频提交/查询虽然本身不慢,但厂商网络抖动时
            //    没有超时的请求会一直挂着,把 Tomcat 线程占死。
            JdkClientHttpRequestFactory factory = new JdkClientHttpRequestFactory(
                    HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(10)).build());
            factory.setReadTimeout(Duration.ofSeconds(60));
            return RestClient.builder()
                    .baseUrl(cfg.getBaseUrl())
                    .requestFactory(factory)
                    .build();
        });
    }

    private String post(String providerName, String path, Object payload, String apiKey) {
        try {
            return clientOf(providerName)
                    .post()
                    .uri(path)
                    .contentType(MediaType.APPLICATION_JSON)
                    .header("Authorization", "Bearer " + apiKey)
                    .body(payload)
                    .retrieve()
                    .body(String.class);
        }
        catch (RuntimeException e) {
            throw new VideoException("调用 MiniMax 视频接口失败:" + e.getMessage(), e);
        }
    }

    private String get(String providerName, String path, String apiKey) {
        try {
            return clientOf(providerName)
                    .get()
                    .uri(path)
                    .header("Authorization", "Bearer " + apiKey)
                    .retrieve()
                    .body(String.class);
        }
        catch (RuntimeException e) {
            throw new VideoException("调用 MiniMax 视频接口失败:" + e.getMessage(), e);
        }
    }

    private JsonNode parse(String raw) {
        if (raw == null || raw.isBlank()) {
            throw new VideoException("MiniMax 视频接口返回空响应");
        }
        JsonNode node = JsonSupport.readTree(raw);
        if (node == null) {
            throw new VideoException("MiniMax 视频接口响应不是合法 JSON");
        }
        return node;
    }

    /** 视频接口调用失败 */
    public static class VideoException extends RuntimeException {
        public VideoException(String message) {
            super(message);
        }

        public VideoException(String message, Throwable cause) {
            super(message, cause);
        }
    }
}
