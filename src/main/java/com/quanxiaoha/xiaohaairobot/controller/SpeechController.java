package com.quanxiaoha.xiaohaairobot.controller;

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

import java.util.Map;

/**
 * TTS 语音合成 —— 把一段文字转成 mp3。
 *
 * <p>调用方:MiniMax 的 OpenAI 兼容端点 {@code POST {base-url}/v1/audio/speech}。
 * 直接用 RestClient 调,不走 Spring AI 的 AudioSpeechModel
 * (那个在 application.yml 里被 audio.speech:"" 关掉了,重新打开要多配一堆东西)。
 *
 * <p>前端默认用浏览器内置的 speechSynthesis,这个接口只是"音质更好"的升级选项,
 * 所以 enabled=false 时返回 501,前端会安静地继续用浏览器 TTS。
 *
 * <p>注意:这个接口会拿 api-key 去调外部服务,**生产环境要加鉴权/限流**。
 */
@RestController
@RequestMapping("/v2/ai")
public class SpeechController {

    private static final Logger log = LoggerFactory.getLogger(SpeechController.class);

    /** 上游单次合成的文本长度上限,超了直接截断(避免被上游 400) */
    private static final int MAX_CHARS = 5000;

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
        // 上游一般有长度上限,超了直接截断
        if (text.length() > MAX_CHARS) {
            text = text.substring(0, MAX_CHARS);
        }
        String useVoice = body.get("voice") instanceof String s && !s.isBlank() ? s : voice;
        float useSpeed = body.get("speed") instanceof Number n ? n.floatValue() : speed;

        byte[] audio;
        try {
            audio = RestClient.builder()
                    .baseUrl(baseUrl)
                    .defaultHeader("Authorization", "Bearer " + apiKey)
                    .build()
                    .post()
                    .uri("/v1/audio/speech")
                    .contentType(MediaType.APPLICATION_JSON)
                    .body(Map.of(
                            "model", model,
                            "input", text,
                            "voice", useVoice,
                            "speed", useSpeed,
                            "response_format", "mp3"))
                    .retrieve()
                    .body(byte[].class);
        } catch (RuntimeException e) {
            log.warn("[tts] 调用失败: {}", e.getMessage());
            return ResponseEntity.status(502).build();
        }
        if (audio == null || audio.length == 0) {
            return ResponseEntity.status(502).build();
        }
        log.info("[tts] 合成成功 chars={} bytes={}", text.length(), audio.length);
        return ResponseEntity.ok()
                .contentType(MediaType.parseMediaType("audio/mpeg"))
                .body(audio);
    }
}
