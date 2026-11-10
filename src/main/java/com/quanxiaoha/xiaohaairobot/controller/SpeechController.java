package com.quanxiaoha.xiaohaairobot.controller;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.swagger.v3.oas.annotations.tags.Tag;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.client.RestClient;

import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * TTS 语音合成 —— 把一段文字转成 mp3。
 *
 * <p>调用方:MiniMax 原生 TTS 接口 {@code POST {base-url}/v1/t2a_v2}。
 * <p>⚠️ <b>不是</b> OpenAI 那个 {@code /v1/audio/speech} —— MiniMax 没有这个路由,调了是 404
 * (实测:404 page not found)。用 RestClient 直接调,不走 Spring AI 的 AudioSpeechModel
 * (那个在 application.yml 里被 audio.speech:"" 关掉了,重新打开要多配一堆东西)。
 *
 * <p><b>MiniMax 原生格式和 OpenAI 风格差这几处</b>:
 * <ul>
 *   <li>正文字段是 {@code text},不是 {@code input}</li>
 *   <li>音色/语速在 {@code voice_setting.voice_id} / {@code voice_setting.speed} 里,不是顶层</li>
 *   <li>响应是 JSON,音频在 {@code data.audio} 里,是<b>十六进制字符串</b>,要自己解码</li>
 *   <li>HTTP 200 不代表成功 —— 业务失败在 {@code base_resp.status_code}(0 才算成功),
 *       不检查的话,音色 id 写错这种错误会被当成成功,最后只剩一个看不出原因的 502</li>
 * </ul>
 *
 * <p>前端默认用浏览器内置的 speechSynthesis,这个接口只是"音质更好"的升级选项,
 * 所以 enabled=false 时返回 501,前端会安静地继续用浏览器 TTS。
 *
 * <p>⚠️ 这个接口会拿 api-key 去调外部服务,生产环境要加鉴权/限流。
 */
@RestController
@RequestMapping("/v2/ai")
@Tag(name = "语音 · TTS", description = "/v2/ai/speech —— 文字转 mp3(MiniMax 原生 t2a_v2)")
public class SpeechController {

    private static final Logger log = LoggerFactory.getLogger(SpeechController.class);

    /**
     * Jackson 2(和项目其它地方一致)。
     *
     * <p>响应体先用 {@code String} 接再自己解析,不直接让 RestClient 反序列化成 JsonNode ——
     * classpath 上 Jackson 2 / Jackson 3 都在,Spring 默认用的是哪个 converter 会变,
     * 让它反序列化成 Jackson 2 的 JsonNode 有踩坑风险。自己 new 一个 ObjectMapper 最稳。
     */
    private final ObjectMapper mapper = new ObjectMapper();

    @Value("${app.tts.enabled:false}")
    private boolean enabled;

    @Value("${app.tts.base-url:https://api.minimaxi.com}")
    private String baseUrl;

    @Value("${app.tts.api-key:}")
    private String apiKey;

    @Value("${app.tts.model:speech-02-hd}")
    private String model;

    @Value("${app.tts.voice:female-shaonv}")
    private String voice;

    @Value("${app.tts.speed:1.0}")
    private float speed;

    /** 单次合成最多多少字(超了截断) */
    @Value("${app.tts.max-chars:5000}")
    private int maxChars;

    /**
     * 文字转语音。
     *
     * @param body 形如 {"text":"要念的内容","voice":"female-shaonv"(可选),"speed":1.0(可选)}
     * @return mp3 音频字节流
     */
    @PostMapping(value = "/speech", produces = "audio/mpeg")
    public ResponseEntity<byte[]> speech(@RequestBody Map<String, Object> body) {
        if (!enabled) {
            // 前端会安静地回退到浏览器内置 TTS
            return ResponseEntity.status(501).build();
        }
        String text = String.valueOf(body.getOrDefault("text", "")).trim();
        if (text.isEmpty()) {
            return ResponseEntity.badRequest().build();
        }
        if (text.length() > maxChars) {
            text = text.substring(0, maxChars);
        }
        String useVoice = body.get("voice") instanceof String s && !s.isBlank() ? s : voice;
        float useSpeed = body.get("speed") instanceof Number n ? n.floatValue() : speed;

        // MiniMax 原生格式:正文叫 text,音色/语速在 voice_setting 里
        Map<String, Object> voiceSetting = new LinkedHashMap<>();
        voiceSetting.put("voice_id", useVoice);
        voiceSetting.put("speed", useSpeed);
        voiceSetting.put("vol", 1);
        voiceSetting.put("pitch", 0);

        Map<String, Object> audioSetting = new LinkedHashMap<>();
        audioSetting.put("sample_rate", 32000);
        audioSetting.put("bitrate", 128000);
        audioSetting.put("format", "mp3");
        audioSetting.put("channel", 1);

        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("model", model);
        payload.put("text", text);
        payload.put("stream", false);
        payload.put("voice_setting", voiceSetting);
        payload.put("audio_setting", audioSetting);

        String raw;
        try {
            raw = RestClient.builder()
                    .baseUrl(baseUrl)
                    .defaultHeader("Authorization", "Bearer " + apiKey)
                    .build()
                    .post()
                    .uri("/v1/t2a_v2")
                    .contentType(MediaType.APPLICATION_JSON)
                    .body(payload)
                    .retrieve()
                    .body(String.class);
        } catch (RuntimeException e) {
            log.warn("[tts] 调用失败: {}", e.getMessage());
            return ResponseEntity.status(502).build();
        }
        if (raw == null || raw.isBlank()) {
            return ResponseEntity.status(502).build();
        }

        JsonNode resp;
        try {
            resp = mapper.readTree(raw);
        } catch (Exception e) {
            log.warn("[tts] 响应不是合法 JSON: {}", e.getMessage());
            return ResponseEntity.status(502).build();
        }

        // ⚠️ 上游 HTTP 200 不代表成功 —— 业务失败在 base_resp.status_code 里
        JsonNode baseResp = resp.path("base_resp");
        int statusCode = baseResp.path("status_code").asInt(-1);
        if (statusCode != 0) {
            log.warn("[tts] 上游返回失败 statusCode={} msg={}",
                    statusCode, baseResp.path("status_msg").asText(""));
            return ResponseEntity.status(502).build();
        }

        // data.audio 是十六进制字符串,解码才是 mp3 字节
        String hex = resp.path("data").path("audio").asText("");
        if (hex.isEmpty()) {
            log.warn("[tts] 上游没返回音频,extra_info={}", resp.path("extra_info"));
            return ResponseEntity.status(502).build();
        }
        byte[] audio;
        try {
            audio = HexFormat.of().parseHex(hex);
        } catch (IllegalArgumentException e) {
            log.warn("[tts] 音频 hex 解码失败: {}", e.getMessage());
            return ResponseEntity.status(502).build();
        }
        if (audio.length == 0) {
            return ResponseEntity.status(502).build();
        }
        log.info("[tts] 合成成功 chars={} bytes={}", text.length(), audio.length);
        return ResponseEntity.ok()
                .contentType(MediaType.parseMediaType("audio/mpeg"))
                .body(audio);
    }
}
