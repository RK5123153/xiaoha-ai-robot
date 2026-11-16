package com.quanxiaoha.xiaohaairobot.controller;

import com.quanxiaoha.xiaohaairobot.config.TtsClient;
import com.quanxiaoha.xiaohaairobot.config.TtsProperties;
import com.quanxiaoha.xiaohaairobot.support.GeneratedMediaStore;
import com.quanxiaoha.xiaohaairobot.support.GeneratedMediaStore.Kind;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.annotation.Resource;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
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
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 文生音频 —— 把一段文字合成为音频文件。
 *
 * <p><b>用的什么模型</b>:MiniMax 的 TTS(和 {@code /v2/ai/speech} 同一个,
 * {@code app.tts.*} 配置),<b>不需要引厂商 SDK</b>。
 *
 * <p><b>和已有 {@code /v2/ai/speech} 的区别</b>:
 * <ul>
 *   <li>{@code /v2/ai/speech}:直接返回 mp3 <b>字节流</b> —— 适合「点朗读,当场听」,
 *       前端拿到 blob 直接播,关掉页面就没了</li>
 *   <li>{@code /v11/ai/text2audio}(本类):合成后<b>落盘</b>,返回一份「素材」——
 *       有稳定链接、可以反复播放 / 下载 / 分享(带货配音、课程音频这类场景)</li>
 * </ul>
 *
 * <p><b>和教程版的三个差别</b>:
 * <ol>
 *   <li><b>不引 dashscope-sdk-java</b>:MiniMax 的 TTS 是自己的原生协议
 *       ({@code POST {base-url}/v1/t2a_v2}),本来就得自己发 HTTP;
 *       教程引百炼的 CosyVoice SDK 是因为要用它自带的音色体系</li>
 *   <li><b>不写死路径</b>:教程写的是 {@code E:\\result-audio.mp3}(换台机器就废了),
 *       这里落盘目录走配置,文件名带时间戳,并通过接口对外提供</li>
 *   <li><b>不只返回 "success"</b>:返回结构化 JSON(链接、时长、字数、音色),
 *       前端直接就能渲染</li>
 * </ol>
 *
 * <p><b>音色</b>:见 {@code app.tts.voices} 清单(都是实测能用的),
 * 也可以用 {@code GET /v11/ai/voices} 拿。
 *
 * <p><b>接口</b>:
 * <ul>
 *   <li>{@code GET /v11/ai/text2audio?prompt=...} —— 合成 + 落盘</li>
 *   <li>{@code POST /v11/ai/text2audio} —— 同上,文案放 JSON body(长文案别塞 URL)</li>
 *   <li>{@code GET /v11/ai/audio/{name}} —— 播放/下载已生成的音频</li>
 *   <li>{@code GET /v11/ai/voices} —— 可用音色清单</li>
 * </ul>
 */
@RestController
@RequestMapping("/v11/ai")
@Tag(name = "语音 · 文生音频", description = "/v11/ai/** —— 文字合成音频并落盘(MiniMax TTS)")
public class Text2AudioController {

    private static final Logger log = LoggerFactory.getLogger(Text2AudioController.class);

    /** TTS 客户端(MiniMax 原生协议) */
    @Resource
    private TtsClient ttsClient;

    /** TTS 配置 */
    @Resource
    private TtsProperties ttsProps;

    /** 生成产物落盘仓库(图 / 音频 / 视频共用一个) */
    @Resource
    private GeneratedMediaStore mediaStore;

    // ────────────────────────── 文生音频 ──────────────────────────

    /**
     * 文生音频(GET)。
     *
     * @param prompt  要念的文案(必填)
     * @param voice   音色 id(默认用配置里的)
     * @param speed   语速 0.5~2.0(默认用配置里的)
     * @param vol     音量(默认 1)
     * @param pitch   音调(默认 0)
     * @param emotion 情绪(happy/sad/angry/fearful/disgusted/surprised/neutral,可选)
     */
    @GetMapping("/text2audio")
    public Map<String, Object> text2audio(
            @RequestParam(value = "prompt") String prompt,
            @RequestParam(value = "voice", defaultValue = "") String voice,
            @RequestParam(value = "speed", required = false) Float speed,
            @RequestParam(value = "vol", required = false) Float vol,
            @RequestParam(value = "pitch", required = false) Integer pitch,
            @RequestParam(value = "emotion", defaultValue = "") String emotion) {
        return synthesize(prompt, voice, speed, vol, pitch, emotion);
    }

    /**
     * 文生音频(POST,文案放 body)。
     *
     * <p>带货文案那种又长又带标点的文本塞 URL 会很难看,也会撞网关的 URL 长度限制。
     */
    @PostMapping("/text2audio")
    public Map<String, Object> text2audioPost(@RequestBody Text2AudioRequest request) {
        // 空校验统一放在 synthesize 里(GET / POST 两个入口共用,避免写两遍)
        return synthesize(request == null ? null : request.prompt(), request == null ? null : request.voice(),
                request == null ? null : request.speed(), request == null ? null : request.vol(),
                request == null ? null : request.pitch(), request == null ? null : request.emotion());
    }

    /** POST 请求体 */
    public record Text2AudioRequest(String prompt, String voice, Float speed,
                                    Float vol, Integer pitch, String emotion) {
    }

    // ────────────────────────── 播放 / 音色清单 ──────────────────────────

    /**
     * 播放 / 下载已生成的音频。
     *
     * <p>文件名只允许字母数字和 {@code . _ -}(在 {@code GeneratedMediaStore} 里校验),
     * 挡掉路径穿越。
     */
    @GetMapping("/audio/{name}")
    public ResponseEntity<org.springframework.core.io.Resource> audio(@PathVariable String name) {
        org.springframework.core.io.Resource resource = mediaStore.load(Kind.AUDIO, name);
        if (resource == null) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, "音频不存在:" + name);
        }
        return ResponseEntity.ok()
                .contentType(MediaType.parseMediaType("audio/mpeg"))
                // 音频内容不变,可以让浏览器缓存住
                .cacheControl(CacheControl.maxAge(Duration.ofDays(30)).cachePublic())
                .body(resource);
    }

    /**
     * 可用音色清单 —— 前端渲染「音色选择器」用。
     *
     * <p>清单里的每个 id 都是<b>实测</b>能合成成功的(厂商返回 status_code=0),
     * 不会出现「前端选了、后台报 voice id not exist」的情况。
     */
    @GetMapping("/voices")
    public List<TtsProperties.Voice> voices() {
        return ttsProps.getVoices();
    }

    // ────────────────────────── 内部方法 ──────────────────────────

    private Map<String, Object> synthesize(String prompt, String voiceParam, Float speed,
                                           Float vol, Integer pitch, String emotionParam) {
        if (!ttsProps.isEnabled()) {
            throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE,
                    "TTS 没开(app.tts.enabled=false)。TTS 是按量计费的,确认要开再打开。");
        }
        String text = prompt == null ? "" : prompt.trim();
        if (text.isEmpty()) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "prompt 不能为空");
        }
        // 超长文案截断(和 /v2/ai/speech 一个口径)
        int maxChars = ttsProps.getMaxChars();
        if (text.length() > maxChars) {
            text = text.substring(0, maxChars);
        }

        String voice = (voiceParam == null || voiceParam.isBlank()) ? null : voiceParam;
        String emotion = (emotionParam == null || emotionParam.isBlank()) ? null : emotionParam;

        log.info("[v11] 文生音频 voice={} speed={} chars={}", voice, speed, text.length());

        TtsClient.TtsResult result;
        try {
            result = ttsClient.synthesize(text, voice, speed, vol, pitch, emotion);
        }
        catch (TtsClient.TtsException e) {
            // 上游说「音色不存在(2054)/ 音色没权限(2042)」→ 调用方能自己改的参数问题,给 400;
            // 其它(网络挂了、key 无效)算上游问题,给 502。
            // ⚠️ 判断依据是<b>状态码</b>,不是错误消息里的字样 ——
            //    靠嗅探字符串的话,上游改个文案就失效("access" 这种词还会误命中)。
            Integer upstream = e.getUpstreamStatus();
            boolean paramIssue = upstream != null && (upstream == 2054 || upstream == 2042);
            throw new ResponseStatusException(paramIssue ? HttpStatus.BAD_REQUEST : HttpStatus.BAD_GATEWAY,
                    e.getMessage(), e);
        }

        String name = mediaStore.save(Kind.AUDIO, result.audio());

        Map<String, Object> out = new LinkedHashMap<>();
        out.put("voice", result.voice());
        out.put("model", result.model());
        out.put("url", "/v11/ai/audio/" + name);
        out.put("bytes", result.audio().length);
        out.put("durationMs", result.durationMs());
        out.put("wordCount", result.wordCount());
        return out;
    }
}
