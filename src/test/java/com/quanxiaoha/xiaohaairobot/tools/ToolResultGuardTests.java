package com.quanxiaoha.xiaohaairobot.tools;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * {@link ToolResultGuard} 的单元测试 —— <b>不联网</b>(探测器是假的)。
 *
 * <p>覆盖的是「上游给的图片地址失效了」这条链路:MCP 的返回值是双层 JSON,
 * 图片地址藏在里层的字符串里,探测器要能把失效的那个换成还能用的那个。
 */
class ToolResultGuardTests {

    /** 假探测器:只有 alive 里的地址算活着 */
    private static ToolResultGuard guard(Set<String> alive) {
        return new ToolResultGuard(alive::contains);
    }

    /** MCP 返回值的真实形状:外层数组 → text 字段 → 里层 JSON 字符串 */
    private static String mcpResult(String innerJson) {
        return "[{\"type\":\"text\",\"text\":" + quote(innerJson) + "}]";
    }

    private static String quote(String raw) {
        return "\"" + raw.replace("\\", "\\\\").replace("\"", "\\\"").replace("\n", "\\n") + "\"";
    }

    @Test
    @DisplayName("失效的图片地址 → 换成同一组里还能用的那个")
    void deadUrlReplacedByAliveSibling() {
        ToolResultGuard guard = guard(Set.of("https://q1.qlogo.cn/g?b=qq&nk=2081926426&s=640"));

        String result = guard.repair(mcpResult("""
                {"code":200,"data":{"avatar_apiurl_1":"https://q.qlogo.cn/headimg_d?dst_uin=2081926426&spec=640",\
                "avatar_apiurl_2":"https://q1.qlogo.cn/g?b=qq&nk=2081926426&s=640",\
                "avatar_apiurl_3":"https://q2.qlogo.cn/headimg_d?dst_uin=2081926426&spec=640"}}"""));

        // 三个字段都应该指向那个能用的地址
        assertTrue(result.contains("https://q1.qlogo.cn/g?b=qq&nk=2081926426&s=640"), "应换成可用地址:" + result);
        assertTrue(!result.contains("headimg_d"), "失效地址应被替换掉:" + result);
        // 里层的其它字段不能丢(注意:里层 JSON 在外层里是「字符串」,引号被转义了)
        assertTrue(result.contains("code"), "原有字段不能丢:" + result);
    }

    @Test
    @DisplayName("全都失效 → 原样返回(让模型如实告诉用户取不到图)")
    void allDeadKeepsOriginal() {
        ToolResultGuard guard = guard(Set.of());

        String inner = "{\"avatar_apiurl_1\":\"https://a.example/1.png\",\"avatar_apiurl_2\":\"https://b.example/2.png\"}";
        String result = guard.repair(mcpResult(inner));

        assertTrue(result.contains("https://a.example/1.png"), "应保留原地址:" + result);
        assertTrue(result.contains("https://b.example/2.png"), "应保留原地址:" + result);
    }

    @Test
    @DisplayName("地址都活着 → 不改一个字")
    void allAliveUntouched() {
        ToolResultGuard guard = guard(Set.of("https://a.example/1.png", "https://b.example/2.png"));

        String inner = "{\"avatar_apiurl_1\":\"https://a.example/1.png\",\"avatar_apiurl_2\":\"https://b.example/2.png\"}";
        String result = guard.repair(mcpResult(inner));

        assertTrue(result.contains("https://a.example/1.png"));
        assertTrue(result.contains("https://b.example/2.png"));
    }

    @Test
    @DisplayName("只有一个 URL → 没有候选可比,不动它")
    void singleUrlUntouched() {
        ToolResultGuard guard = guard(Set.of());

        String result = guard.repair("{\"img\":\"https://a.example/1.png\"}");
        assertTrue(result.contains("https://a.example/1.png"), "应保留原地址:" + result);
    }

    @Test
    @DisplayName("不是 JSON / 没有 URL → 原样返回")
    void nonJsonUntouched() {
        ToolResultGuard guard = guard(Set.of());

        assertEquals("就是一段文字", guard.repair("就是一段文字"));
        assertEquals("", guard.repair(""));
        assertEquals(null, guard.repair(null));
    }

    @Test
    @DisplayName("不同对象里的 URL 不互相替换(可能是不同的图)")
    void differentObjectsNotMixed() {
        ToolResultGuard guard = guard(Set.of("https://alive.example/x.png"));

        String inner = "{\"first\":\"https://dead.example/a.png\",\"second\":{\"img\":\"https://alive.example/x.png\"}}";
        String result = guard.repair(mcpResult(inner));

        // 死地址所在的「first」是独立对象,旁边没有候选 → 不该被换成别的对象的地址
        assertTrue(result.contains("https://dead.example/a.png"), "跨对象不该替换:" + result);
        assertTrue(result.contains("https://alive.example/x.png"), "活地址应保留:" + result);
    }

    @Test
    @DisplayName("非 http 协议的地址一律不碰")
    void nonHttpUrlIgnored() {
        ToolResultGuard guard = guard(Set.of("https://alive.example/x.png"));

        String inner = "{\"a\":\"file:///etc/passwd\",\"b\":\"ftp://x/y.png\"}";
        String result = guard.repair(mcpResult(inner));

        assertTrue(result.contains("file:///etc/passwd"), "不该动非 http 地址:" + result);
        assertTrue(result.contains("ftp://x/y.png"));
    }

    @Test
    @DisplayName("普通 JSON(单层)也能处理")
    void plainJsonHandled() {
        ToolResultGuard guard = guard(Set.of("https://alive.example/x.png"));

        String result = guard.repair("{\"a\":\"https://dead.example/a.png\",\"b\":\"https://alive.example/x.png\"}");
        assertTrue(result.contains("https://alive.example/x.png"));
        assertTrue(!result.contains("dead.example"), "死地址应被替换:" + result);
    }

    @Test
    @DisplayName("数组太长 → 只留前 N 个元素(实测 20 个仓库 = 13 万字符,会把上下文撑爆)")
    void longArrayIsTrimmed() {
        ToolResultGuard guard = guard(Set.of());
        guard.setMaxArrayItems(3);

        StringBuilder items = new StringBuilder();
        for (int i = 1; i <= 10; i++) {
            items.append(i > 1 ? "," : "").append("{\"n\":").append(i).append("}");
        }
        String result = guard.repair("{\"items\":[" + items + "]}");

        assertTrue(result.contains("\"n\":3"), "前 3 个应保留:" + result);
        assertTrue(!result.contains("\"n\":4"), "第 4 个及以后应被裁掉:" + result);
    }

    @Test
    @DisplayName("非 JSON 的超长文本 → 按字符数截断,并留个标记")
    void longTextIsTruncated() {
        ToolResultGuard guard = guard(Set.of());
        guard.setMaxStringChars(50);

        String result = guard.repair("{\"text\":\"" + "x".repeat(500) + "\"}");

        assertTrue(result.contains("已截断"), "应留下截断标记:" + result);
        assertTrue(result.length() < 200, "应被砍短:" + result.length());
    }

    @Test
    @DisplayName("探测器说活着就是活着 —— 逻辑不依赖真实网络")
    void probeResultUsed() {
        // ⚠️ 必须用线程安全的集合:体检是**并发**探活的(几个 CDN 的往返时间重叠),
        //    普通 ArrayList 并发 add 会丢更新,断言会随机挂
        List<String> probed = new java.util.concurrent.CopyOnWriteArrayList<>();
        ToolResultGuard guard = new ToolResultGuard(url -> {
            probed.add(url);
            return url.contains("alive");
        });

        guard.repair("{\"a\":\"https://x.example/1.png\",\"b\":\"https://alive.example/2.png\"}");

        assertEquals(2, probed.size(), "两个候选都该被探一次");
    }
}
