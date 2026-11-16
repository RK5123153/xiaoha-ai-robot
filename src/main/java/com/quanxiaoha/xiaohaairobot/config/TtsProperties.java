package com.quanxiaoha.xiaohaairobot.config;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.List;

/**
 * 语音合成(TTS)的配置 —— 对应 {@code app.tts.*}。
 *
 * <p>用 {@code @ConfigurationProperties} 而不是一堆 {@code @Value}:
 * 字段多、还有列表(音色清单),而且类型(枚举/嵌套对象)比字符串安全。
 */
@Component
@ConfigurationProperties(prefix = "app.tts")
public class TtsProperties {

    /**
     * 开关。关掉时 {@code /v2/ai/speech} 返回 501(前端安静回退到浏览器内置 TTS),
     * {@code /v11/ai/text2audio} 返回 503。
     *
     * <p>⚠️ TTS 是<b>按量计费</b>的,生产环境默认关。
     */
    private boolean enabled;

    /** MiniMax 原生 TTS 接口的根地址(注意:项目里 chat 模型的 base-url 带 /anthropic,TTS 不用) */
    private String baseUrl = "https://api.minimaxi.com";

    /** API key */
    private String apiKey = "";

    /** 模型 ID(speech-02-hd / speech-02-turbo / speech-01-hd ...) */
    private String model = "speech-02-hd";

    /** 默认音色 */
    private String voice = "female-shaonv";

    /** 默认语速(0.5~2.0) */
    private float speed = 1.0f;

    /** 单次合成最多多少字(超了截断) */
    private int maxChars = 5000;

    /** 可用音色清单(实测 status_code=0 的那些),供 {@code /v11/ai/voices} 返回 */
    private List<Voice> voices = new ArrayList<>();

    /**
     * 一个音色。
     *
     * @param id   MiniMax 的 voice_id(真正发给厂商的就是它)
     * @param name 中文名(前端展示用)
     * @param desc 简单说明(前端展示用)
     */
    public record Voice(String id, String name, String desc) {
    }

    public boolean isEnabled() { return enabled; }
    public void setEnabled(boolean enabled) { this.enabled = enabled; }
    public String getBaseUrl() { return baseUrl; }
    public void setBaseUrl(String baseUrl) { this.baseUrl = baseUrl; }
    public String getApiKey() { return apiKey; }
    public void setApiKey(String apiKey) { this.apiKey = apiKey; }
    public String getModel() { return model; }
    public void setModel(String model) { this.model = model; }
    public String getVoice() { return voice; }
    public void setVoice(String voice) { this.voice = voice; }
    public float getSpeed() { return speed; }
    public void setSpeed(float speed) { this.speed = speed; }
    public int getMaxChars() { return maxChars; }
    public void setMaxChars(int maxChars) { this.maxChars = maxChars; }
    public List<Voice> getVoices() { return voices; }
    public void setVoices(List<Voice> voices) { this.voices = voices; }
}
