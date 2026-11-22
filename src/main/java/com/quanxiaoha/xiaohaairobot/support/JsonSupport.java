package com.quanxiaoha.xiaohaairobot.support;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * 结构化对象的 JSON 序列化(用 Jackson);{@link StreamPayload} 负责文本分片的 SSE 信封,两者分工不同。
 *
 * <p>⚠ classpath 上同时有 Jackson 2({@code com.fasterxml})和 Jackson 3({@code tools.jackson}),这里显式用 Jackson 2 的类型,避免「注入到哪个」不确定。
 */
public final class JsonSupport {

    private static final Logger log = LoggerFactory.getLogger(JsonSupport.class);

    private static final ObjectMapper MAPPER = new ObjectMapper();

    private JsonSupport() {
    }

    /**
     * 共享的 Jackson 2 {@link ObjectMapper}。
     *
     * <p>⚠️ 别改这个共享实例的配置(比如开 INDENT_OUTPUT),会影响所有调用方;要定制就自己 clone。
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
