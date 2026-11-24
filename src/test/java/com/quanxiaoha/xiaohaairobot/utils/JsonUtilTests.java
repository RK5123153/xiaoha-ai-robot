package com.quanxiaoha.xiaohaairobot.utils;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * {@link JsonUtil} 的单元测试 —— 不起 Spring 上下文,直接用默认 mapper。
 *
 * <p>验的是「Jackson 3 的门面封装有没有用对」:转 JSON、反序列化、Map/List/Set 的泛型转换。
 */
class JsonUtilTests {

    /** 测试用的数据对象 */
    record Demo(String name, int age) {
    }

    @Test
    @DisplayName("对象 → JSON → 对象,来回不丢字段")
    void roundTrip() {
        String json = JsonUtil.toJsonString(new Demo("小哈", 3));
        assertTrue(json.contains("\"name\":\"小哈\""), "应该转出 name 字段:" + json);

        Demo back = JsonUtil.parseObject(json, Demo.class);
        assertEquals("小哈", back.name());
        assertEquals(3, back.age());
    }

    @Test
    @DisplayName("反序列化:忽略未知字段(不报错)")
    void ignoreUnknownProperty() {
        Demo demo = JsonUtil.parseObject("{\"name\":\"小哈\",\"age\":3,\"extra\":\"x\"}", Demo.class);
        assertEquals("小哈", demo.name());
    }

    @Test
    @DisplayName("空串 / null → 返回 null,而不是抛异常")
    void blankReturnsNull() {
        assertNull(JsonUtil.parseObject("", Demo.class));
        assertNull(JsonUtil.parseObject("   ", Demo.class));
        assertNull(JsonUtil.parseObject(null, Demo.class));
    }

    @Test
    @DisplayName("转 Map / List / Set")
    void collections() {
        Map<String, Integer> map = JsonUtil.parseMap("{\"a\":1,\"b\":2}", String.class, Integer.class);
        assertEquals(2, map.size());
        assertEquals(1, map.get("a"));

        List<Demo> list = JsonUtil.parseList("[{\"name\":\"甲\",\"age\":1}]", Demo.class);
        assertEquals(1, list.size());
        assertEquals("甲", list.get(0).name());

        Set<String> set = JsonUtil.parseSet("[\"x\",\"y\",\"x\"]", String.class);
        assertEquals(2, set.size(), "Set 应该去重");
    }

    @Test
    @DisplayName("null 对象 → \"null\" 字符串")
    void nullObject() {
        assertEquals("null", JsonUtil.toJsonString(null));
    }
}
