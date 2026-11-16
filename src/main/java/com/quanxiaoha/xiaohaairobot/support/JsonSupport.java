package com.quanxiaoha.xiaohaairobot.support;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * 结构化对象的 JSON 序列化 —— 和 {@link StreamPayload} 分工:
 *
 * <ul>
 *   <li>{@link StreamPayload} —— <b>文本分片</b>的 SSE 信封({@code {"v":"..."}}),
 *       手写转义,零依赖,是全项目的 SSE 协议标准,不要改它</li>
 *   <li>本类 —— <b>结构化对象</b>(任务状态、生成结果 map)的序列化,用 Jackson</li>
 * </ul>
 *
 * <p><b>为什么这里用 Jackson 而 StreamPayload 不用</b>:
 * StreamPayload 手写是因为它要保证「一个分片永远只占一行」且不依赖任何 ObjectMapper
 * 的注入来源;而结构化对象有嵌套、有 null、有各种类型,手写转义必然漏
 * (项目里就出现过手写版不转义控制字符,导致 SSE data 被拆成多行、前端 JSON.parse 直接炸)。
 *
 * <p><b>为什么自己 new 而不是注入</b>:本项目 classpath 上同时有 Jackson 2
 * ({@code com.fasterxml})和 Jackson 3({@code tools.jackson},Spring Boot 4 的默认),
 * 注入 {@code ObjectMapper} 会「注入到哪个」变得不确定。这里显式用 Jackson 2 的类型,
 * 行为完全可控。
 *
 * <p>{@link ObjectMapper} 的序列化是线程安全的,这里用一个静态共享实例即可。
 */
public final class JsonSupport {

    private static final Logger log = LoggerFactory.getLogger(JsonSupport.class);

    private static final ObjectMapper MAPPER = new ObjectMapper();

    private JsonSupport() {
    }

    /**
     * 共享的 Jackson 2 {@link ObjectMapper}。
     *
     * <p>项目里原来有 4 处各 {@code new ObjectMapper()}(TtsClient / VideoClient /
     * FeedbackRepository / FileChatMemoryRepository)。ObjectMapper 本身是线程安全的,
     * 序列化开销主要在第一次(要建 serializer 缓存),没必要每个类建一个。
     *
     * <p>⚠️ <b>不要改这个实例的配置</b>(比如开 INDENT_OUTPUT):它是共享的,
     * 改了会影响所有调用方。要局部定制就自己 clone 一份。
     */
    public static ObjectMapper mapper() {
        return MAPPER;
    }

    /**
     * 解析 JSON 字符串成 Jackson 的树模型。
     *
     * @param raw JSON 文本
     * @return 树模型;解析失败返回 {@code null}
     */
    public static JsonNode readTree(String raw) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        try {
            return MAPPER.readTree(raw);
        }
        catch (JsonProcessingException e) {
            log.warn("[json] 解析失败: {}", e.getMessage());
            return null;
        }
    }

    /**
     * 把对象序列化成 JSON 字符串。
     *
     * @param value 要序列化的对象(可以是 Map / record / POJO)
     * @return JSON 文本;序列化失败时返回 {@code "{}"}(宁可内容少,也不要发非法 JSON)
     */
    public static String toJson(Object value) {
        try {
            return MAPPER.writeValueAsString(value);
        }
        catch (JsonProcessingException e) {
            log.warn("[json] 序列化失败: {}", e.getMessage());
            return "{}";
        }
    }
}
