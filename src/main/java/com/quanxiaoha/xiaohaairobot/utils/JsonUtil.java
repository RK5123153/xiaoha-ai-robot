package com.quanxiaoha.xiaohaairobot.utils;

import org.apache.commons.lang3.StringUtils;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.SerializationFeature;
import tools.jackson.databind.json.JsonMapper;

import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * JSON 工具类 —— 静态门面,不用到处注入 {@code ObjectMapper}。
 *
 * <p>⚠️ <b>Spring Boot 4 用的是 Jackson 3</b>(包名 {@code tools.jackson.*}),不是 Jackson 2 的
 * {@code com.fasterxml.jackson.*}。Jackson 3 的异常是<b>非受检</b>的(继承 {@code RuntimeException}),
 * 所以这几个方法不用声明 throws。
 *
 * <p>⚠️ 默认的 mapper 在 {@link com.quanxiaoha.xiaohaairobot.config.JsonUtilInitializer} 里
 * 会被换成 <b>Spring 容器里那个</b>(带 {@code JacksonConfig} 的个性化配置)——
 * 不然同一份数据,用容器外的 mapper 转出来的 JSON 和接口返回的 JSON 格式会不一样。
 */
public class JsonUtil {

    /**
     * 共享的 mapper。
     *
     * <p>volatile:启动期会被 {@code JsonUtilInitializer} 换成 Spring 容器里那个,
     * 而业务线程随时可能在读 —— 不加 volatile 可能读到「换了一半」的值。
     */
    private static volatile ObjectMapper objectMapper = JsonMapper.builder()
            .disable(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES)
            .disable(SerializationFeature.FAIL_ON_EMPTY_BEANS)
            .build();

    private JsonUtil() {
    }

    /**
     * 初始化:换成 Spring 容器里配置好的 mapper(由 {@code JsonUtilInitializer} 在启动时调用)。
     *
     * @param objectMapper Spring 自动装配出来的 ObjectMapper(Jackson 3)
     */
    public static void init(ObjectMapper objectMapper) {
        JsonUtil.objectMapper = objectMapper;
    }

    /** 当前在用的 mapper(测试里可能用到) */
    public static ObjectMapper mapper() {
        return objectMapper;
    }

    /**
     * 把对象转成 JSON 字符串。
     *
     * @param obj 任意对象
     * @return JSON 字符串
     */
    public static String toJsonString(Object obj) {
        return objectMapper.writeValueAsString(obj);
    }

    /**
     * 把 JSON 字符串转成指定类型的对象。
     *
     * @param jsonStr JSON 字符串
     * @param clazz   目标类型
     * @param <T>     目标类型
     * @return 转换结果;入参为空串/null 时返回 null
     */
    public static <T> T parseObject(String jsonStr, Class<T> clazz) {
        if (StringUtils.isBlank(jsonStr)) {
            return null;
        }
        return objectMapper.readValue(jsonStr, clazz);
    }

    /**
     * 把 JSON 字符串转成 Map。
     *
     * @param jsonStr   JSON 字符串
     * @param keyClass  key 类型
     * @param valueClass value 类型
     * @param <K>       key 类型
     * @param <V>       value 类型
     */
    public static <K, V> Map<K, V> parseMap(String jsonStr, Class<K> keyClass, Class<V> valueClass) {
        return objectMapper.readValue(jsonStr,
                objectMapper.getTypeFactory().constructMapType(Map.class, keyClass, valueClass));
    }

    /**
     * 把 JSON 字符串转成 List。
     *
     * @param jsonStr JSON 字符串
     * @param clazz   元素类型
     * @param <T>     元素类型
     */
    public static <T> List<T> parseList(String jsonStr, Class<T> clazz) {
        return objectMapper.readValue(jsonStr,
                objectMapper.getTypeFactory().constructCollectionType(List.class, clazz));
    }

    /**
     * 把 JSON 字符串转成 Set。
     *
     * @param jsonStr JSON 字符串
     * @param clazz   元素类型
     * @param <T>     元素类型
     */
    public static <T> Set<T> parseSet(String jsonStr, Class<T> clazz) {
        return objectMapper.readValue(jsonStr,
                objectMapper.getTypeFactory().constructCollectionType(Set.class, clazz));
    }
}
