package com.quanxiaoha.xiaohaairobot.controller;

import com.quanxiaoha.xiaohaairobot.config.TtsClient;
import com.quanxiaoha.xiaohaairobot.config.TtsProperties;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.annotation.Resource;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;

import java.util.Map;

/**
 * TTS 语音合成 —— 把一段文字转成 mp3。
 *
 * <p>调用方:MiniMax 原生 TTS 接口 {@code POST {base-url}/v1/t2a_v2}。
 * <p>⚠️ <b>不是</b> OpenAI 那个 {@code /v1/audio/speech} —— MiniMax 没有这个路由,调了是 404
 * (实测:404 page not found)。协议细节都收在 {@link TtsClient} 里,本类只管 HTTP 契约。
 *
 * <p>前端默认用浏览器内置的 speechSynthesis,这个接口只是"音质更好"的升级选项,
 * 所以 enabled=false 时返回 501,前端会安静地继续用浏览器 TTS。
 *
 * <p><b>和 {@code /v11/ai/text2audio} 的区别</b>:本接口返回音频<b>字节流</b>
 * (适合「点朗读,当场听」);那边落盘成文件并返回链接(适合做成素材)。
 * 两者共用同一个 {@link TtsClient}。
 *
 * <p>⚠️ 这个接口会拿 api-key 去调外部服务,生产环境要加鉴权/限流。
 */
@RestController
@RequestMapping("/v2/ai")
@Tag(name = "语音 · TTS", description = "/v2/ai/speech —— 文字转 mp3(MiniMax 原生 t2a_v2)")
public class SpeechController {

    private static final Logger log = LoggerFactory.getLogger(SpeechController.class);

    /** TTS 客户端(MiniMax 原生协议) */
    @Resource
    private TtsClient ttsClient;

    /** TTS 配置 */
    @Resource
    private TtsProperties ttsProps;

    /**
     * 文字转语音。
     *
     * @param body 形如 {"text":"要念的内容","voice":"female-shaonv"(可选),"speed":1.0(可选)}
     * @return mp3 音频字节流
     */
    @PostMapping(value = "/speech", produces = "audio/mpeg")
    public ResponseEntity<byte[]> speech(@RequestBody Map<String, Object> body) {
        if (!ttsProps.isEnabled()) {
            // 前端会安静地回退到浏览器内置 TTS(只看状态码,不看 body)
            // 501 = Not Implemented:功能没启用
            throw new ResponseStatusException(HttpStatus.NOT_IMPLEMENTED,
                    "TTS 没开(app.tts.enabled=false)");
        }
        String text = textOf(body);
        if (text.isEmpty()) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "text 不能为空");
        }
        // 超长文本截断(和文生音频接口同一个口径)
        int maxChars = ttsProps.getMaxChars();
        if (text.length() > maxChars) {
            text = text.substring(0, maxChars);
        }
        String voice = body.get("voice") instanceof String s && !s.isBlank() ? s : null;
        Float speed = body.get("speed") instanceof Number n ? n.floatValue() : null;

        try {
            TtsClient.TtsResult result = ttsClient.synthesize(text, voice, speed, null, null, null);
            return ResponseEntity.ok()
                    .contentType(MediaType.parseMediaType("audio/mpeg"))
                    .body(result.audio());
        }
        catch (TtsClient.TtsException e) {
            // 502 = 上游(模型厂商)失败。错误体由 ApiExceptionHandler 统一生成,
            // 前端能拿到具体原因,而不是一个空 body。
            log.warn("[tts] 合成失败: {}", e.getMessage());
            throw new ResponseStatusException(HttpStatus.BAD_GATEWAY, e.getMessage(), e);
        }
    }

    /**
     * 从请求体里取要念的文本。
     *
     * <p>⚠️ 以前是 {@code String.valueOf(body.getOrDefault("text", ""))} ——
     * 传个数字或对象进来会被 {@code String.valueOf} 变成 "12345" / "{...}"
     * 然后<b>真的念出来</b>。这里只接受字符串,其它类型一律当没传。
     */
    private static String textOf(Map<String, Object> body) {
        Object text = body.get("text");
        return (text instanceof String s) ? s.trim() : "";
    }
}
