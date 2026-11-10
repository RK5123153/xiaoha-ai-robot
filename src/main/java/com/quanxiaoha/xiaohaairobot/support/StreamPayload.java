package com.quanxiaoha.xiaohaairobot.support;

/**
 * SSE 分片的 JSON 信封。
 *
 * <p><b>为什么不用 Jackson 自动序列化</b>:本项目的 classpath 上同时存在
 * Jackson 2(com.fasterxml)和 Jackson 3(tools.jackson,Spring Boot 4 的默认),
 * 自己拼字符串可以完全避开"到底注入哪个 ObjectMapper"的问题,
 * 而且转义规则是这次改动的核心,写出来更直观、也更好测。
 *
 * <p><b>为什么必须包 JSON</b>:SSE 规范规定 data 值开头的第一个空格会被浏览器剥掉,
 * 而 Spring 写出来的是「data:」+ 原文(冒号后没有空格),
 * 于是原文的第一个空格就被吃掉了 —— 代码块缩进、Markdown 标记后的空格全丢。
 * 以前靠"前置一个空格"来对冲,只能救**单行**分片:
 * 分片里有换行时 Spring 会拆成多个 data 行,浏览器是**逐行**剥空格的,
 * 续行的缩进照扣不误(实测真实回答里 188 个分片有 45 个被吃掉一个空格)。
 * 包成 JSON 之后 data 值以 "{" 开头,没有空格可剥;
 * 而且 JSON 会把换行转义成两字符的转义序列,一个分片永远只占一行,
 * 不会被 Spring 拆成多个 data 行,缩进也就不会被误伤。
 *
 * <p><b>协议</b>:前端 {@code src/utils/sse.js} 的 {@code parseChunkPayload}
 * 同时认新旧两种格式(旧格式原样返回),所以前后端谁先上线都行;
 * 但后端发 JSON 之前前端必须先上线,否则旧前端会把整段 JSON 当正文显示。
 */
public final class StreamPayload {

    /**
     * 小写十六进制表 —— 控制字符转义时用。
     *
     * <p>不用 {@code String.format("%04x", ...)}:那个方法会走 Locale 的数字集,
     * 在极端 locale(数字不是 ASCII 的地区)下可能吐出非 ASCII 字符,
     * 那就不是合法 JSON 了。这里手工拼,输出永远确定。
     */
    private static final char[] HEX = "0123456789abcdef".toCharArray();

    private StreamPayload() {
    }

    /**
     * 把分片文本包成 JSON 信封:{@code {"v":"文本"}}。
     *
     * @param text 分片原文,一个字符都不改
     * @return 可直接作为 SSE data 值的字符串
     */
    public static String envelope(String text) {
        return "{\"v\":" + jsonString(text) + "}";
    }

    /**
     * 把任意文本转成一个合法的 JSON 字符串字面量(自带两端的引号)。
     *
     * <p>控制字符必须转义成「反斜杠 + u + 4 位十六进制」,
     * 否则拼出来的不是合法 JSON,前端 JSON.parse 会直接抛异常,整个回复就废了。
     */
    public static String jsonString(String text) {
        String s = (text == null) ? "" : text;
        StringBuilder sb = new StringBuilder(s.length() + 16);
        sb.append('"');
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            switch (c) {
                case '"'  -> sb.append("\\\"");
                case '\\' -> sb.append("\\\\");
                case '\n' -> sb.append("\\n");
                case '\r' -> sb.append("\\r");
                case '\t' -> sb.append("\\t");
                case '\b' -> sb.append("\\b");
                case '\f' -> sb.append("\\f");
                default -> {
                    // 其余控制字符(0x00~0x1F)一律转义成「反斜杠 + u + 4 位十六进制」
                    // ⚠️ 注释里也**不能**出现「单个反斜杠 + u」:Java 编译器在词法分析之前
                    //    就处理 Unicode 转义,注释里的反斜杠 u 同样会被当成转义序列,直接编译报错。
                    if (c < 0x20) {
                        appendUnicodeEscape(sb, c);
                    } else {
                        sb.append(c);
                    }
                }
            }
        }
        sb.append('"');
        return sb.toString();
    }

    /** 把一个控制字符写成「反斜杠 + u + 4 位小写十六进制」 */
    private static void appendUnicodeEscape(StringBuilder sb, char c) {
        sb.append("\\u")
                .append(HEX[(c >> 12) & 0xF])
                .append(HEX[(c >> 8) & 0xF])
                .append(HEX[(c >> 4) & 0xF])
                .append(HEX[c & 0xF]);
    }
}
