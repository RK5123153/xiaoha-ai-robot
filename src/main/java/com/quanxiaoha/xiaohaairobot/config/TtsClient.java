package com.quanxiaoha.xiaohaairobot.config;

import com.fasterxml.jackson.databind.JsonNode;
import com.quanxiaoha.xiaohaairobot.support.JsonSupport;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.MediaType;
import org.springframework.http.client.JdkClientHttpRequestFactory;
import org.springframework.stereotype.Component;
import org.springframework.web.client.RestClient;

import java.net.http.HttpClient;
import java.time.Duration;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * MiniMax 原生 TTS 客户端 —— 把「协议细节」集中在一个地方。
 *
 * <p><b>为什么要抽出来</b>:MiniMax 的 t2a_v2 接口有一堆和 OpenAI 不一样的地方
 * (正文叫 {@code text} 不是 {@code input}、音色在 {@code voice_setting} 里、
 * 音频是<b>十六进制字符串</b>、HTTP 200 不代表成功……)。
 * 这些知识原来散在 {@code SpeechController} 里,现在要加第二个 TTS 接口
 * (文生音频落盘)就会复制一份。抽出来之后两个接口共用,改协议只改这一处。
 *
 * <p><b>调用的不是 OpenAI 的 {@code /v1/audio/speech}</b> —— MiniMax 没有这个路由,
 * 调了是 404(实测)。用的是 {@code POST {base-url}/v1/t2a_v2}。
 *
 * <p>⚠️ <b>HTTP 200 ≠ 成功</b>:业务失败在响应的 {@code base_resp.status_code} 里
 * (0 才算成功)。音色 id 写错时返回 2054「voice id not exist」——
 * 不检查这个,上层只会看到一个说不出原因的 502。
 */
@Component
public class TtsClient {

    private static final Logger log = LoggerFactory.getLogger(TtsClient.class);

    private final TtsProperties props;

    /** 复用的 HTTP 客户端(每次调用新建一个 = 每次新建一个连接池) */
    private final RestClient restClient;

    public TtsClient(TtsProperties props) {
        this.props = props;
        // ⚠️ 必须配超时:Spring AI 的 OpenAI/Anthropic 客户端默认 60 秒,
        //    这里虽然短,但厂商偶尔会慢 —— 没有超时就是无限期挂着,线程被占死。
        JdkClientHttpRequestFactory factory = new JdkClientHttpRequestFactory(
                HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(10)).build());
        factory.setReadTimeout(Duration.ofSeconds(120));
        this.restClient = RestClient.builder()
                .baseUrl(props.getBaseUrl())
                .defaultHeader("Authorization", "Bearer " + props.getApiKey())
                .requestFactory(factory)
                .build();
    }

    /**
     * 合成结果。
     *
     * @param audio     mp3 字节
     * @param durationMs 音频时长(毫秒,厂商返回的)
     * @param wordCount 字数(厂商返回的)
     * @param voice     实际用的音色 id
     * @param model     实际用的模型
     */
    public record TtsResult(byte[] audio, int durationMs, int wordCount, String voice, String model) {
    }

    /**
     * 同步合成。
     *
     * @param text     要念的文本
     * @param voice    音色 id(null = 用配置的默认)
     * @param speed    语速(null = 用配置的默认)
     * @param vol      音量(null = 默认 1)
     * @param pitch    音调(null = 默认 0)
     * @param emotion  情绪(null = 不带这个字段)
     * @return 合成结果
     * @throws TtsException 上游失败(音色不存在 / 没权限 / key 无效……)
     */
    public TtsResult synthesize(String text, String voice, Float speed, Float vol, Integer pitch, String emotion) {
        String useVoice = (voice == null || voice.isBlank()) ? props.getVoice() : voice;
        float useSpeed = (speed != null) ? speed : props.getSpeed();

        Map<String, Object> voiceSetting = new LinkedHashMap<>();
        voiceSetting.put("voice_id", useVoice);
        voiceSetting.put("speed", useSpeed);
        voiceSetting.put("vol", (vol != null) ? vol : 1);
        voiceSetting.put("pitch", (pitch != null) ? pitch : 0);
        if (emotion != null && !emotion.isBlank()) {
            voiceSetting.put("emotion", emotion);
        }

        Map<String, Object> audioSetting = new LinkedHashMap<>();
        audioSetting.put("sample_rate", 32000);
        audioSetting.put("bitrate", 128000);
        audioSetting.put("format", "mp3");
        audioSetting.put("channel", 1);

        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("model", props.getModel());
        payload.put("text", text);
        payload.put("stream", false);
        payload.put("voice_setting", voiceSetting);
        payload.put("audio_setting", audioSetting);

        String raw;
        try {
            raw = restClient.post()
                    .uri("/v1/t2a_v2")
                    .contentType(MediaType.APPLICATION_JSON)
                    .body(payload)
                    .retrieve()
                    .body(String.class);
        }
        catch (RuntimeException e) {
            throw new TtsException("调用 MiniMax TTS 失败:" + e.getMessage(), e);
        }
        if (raw == null || raw.isBlank()) {
            throw new TtsException("MiniMax TTS 返回空响应");
        }

        JsonNode resp = JsonSupport.readTree(raw);
        if (resp == null) {
            throw new TtsException("MiniMax TTS 响应不是合法 JSON");
        }

        // ⚠️ HTTP 200 不代表成功 —— 业务失败在 base_resp.status_code 里
        JsonNode baseResp = resp.path("base_resp");
        int statusCode = baseResp.path("status_code").asInt(-1);
        if (statusCode != 0) {
            String msg = baseResp.path("status_msg").asText("");
            log.warn("[tts] 上游返回失败 statusCode={} msg={} voice={}", statusCode, msg, useVoice);
            throw new TtsException("MiniMax TTS 失败(status=" + statusCode + "):" + msg, statusCode);
        }

        // data.audio 是十六进制字符串,解码才是 mp3 字节
        String hex = resp.path("data").path("audio").asText("");
        if (hex.isEmpty()) {
            throw new TtsException("MiniMax TTS 没返回音频:" + resp.path("extra_info").toString());
        }
        byte[] audio;
        try {
            audio = HexFormat.of().parseHex(hex);
        }
        catch (IllegalArgumentException e) {
            throw new TtsException("音频 hex 解码失败:" + e.getMessage(), e);
        }
        if (audio.length == 0) {
            throw new TtsException("MiniMax TTS 返回了空音频");
        }

        JsonNode extra = resp.path("extra_info");
        int durationMs = extra.path("audio_length").asInt(0);
        int wordCount = extra.path("word_count").asInt(0);
        log.info("[tts] 合成成功 voice={} model={} chars={} duration={}ms bytes={}",
                useVoice, props.getModel(), text.length(), durationMs, audio.length);
        return new TtsResult(audio, durationMs, wordCount, useVoice, props.getModel());
    }

    /**
     * TTS 调用失败(上游报错 / 协议不对 / 网络问题)。
     *
     * <p>单独一个异常类型,是为了让 controller 能把它翻译成
     * 「400(参数写错了)/ 502(上游挂了)」而不是一律 500。
     *
     * <p>⚠️ <b>带上游 status_code</b>:以前 controller 靠「错误消息里有没有 'voice id' 字样」
     * 来猜这是不是「参数写错了」—— 上游改个文案就失效,而且 "access" 这种词太宽
     * (access denied / access token 都会误命中)。现在直接看状态码:
     * {@code 2054} = 音色不存在,{@code 2042} = 音色存在但当前 key 没权限 → 都是 400。
     */
    public static class TtsException extends RuntimeException {

        /** 上游的业务状态码(没有则为 null,比如网络错误) */
        private final Integer upstreamStatus;

        public TtsException(String message) {
            this(message, null, null);
        }

        public TtsException(String message, Throwable cause) {
            this(message, null, cause);
        }

        public TtsException(String message, Integer upstreamStatus) {
            this(message, upstreamStatus, null);
        }

        public TtsException(String message, Integer upstreamStatus, Throwable cause) {
            super(message, cause);
            this.upstreamStatus = upstreamStatus;
        }

        /** 上游的业务状态码(没有则为 null) */
        public Integer getUpstreamStatus() {
            return upstreamStatus;
        }
    }
}
