package com.quanxiaoha.xiaohaairobot.support;

import com.quanxiaoha.xiaohaairobot.model.vo.customer.RagHitVO;

import java.util.List;

/**
 * SSE 分片的 JSON 信封。
 *
 * <p>⚠️ <b>必须包 JSON</b>:SSE 会剥掉 data 值开头的第一个空格,包 JSON 后 data 以 "{" 开头没有空格可剥,且换行被转义,一个分片永远只占一行(否则续行缩进会被逐行剥掉)。classpath 上 Jackson 2/3 并存,这里手写转义以避开注入歧义。前端 {@code parseChunkPayload} 认新旧两种格式,但后端发 JSON 之前前端必须先上线。
 */
public final class StreamPayload {

    /**
     * 小写十六进制表 —— 控制字符转义时用。
     *
     * <p>不用 {@code String.format("%04x", ...)}:它走 Locale 的数字集,极端 locale 下可能吐出非 ASCII 字符,那就不是合法 JSON 了。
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
     * 把「联网搜索的来源列表」包成 JSON:{@code [{"title":"…","url":"…"}, …]}。
     *
     * <p>和 {@link #envelope(String)} 分开:来源是<b>数组</b>,不是一段文本 ——
     * 前端按 {@code event: source} 单独解析。
     *
     * @param sources 来源列表
     * @return 可直接作为 SSE data 值的字符串
     */
    public static String sources(List<ChatSource> sources) {
        StringBuilder sb = new StringBuilder("[");
        for (int i = 0; i < sources.size(); i++) {
            if (i > 0) {
                sb.append(',');
            }
            ChatSource source = sources.get(i);
            sb.append("{\"title\":").append(jsonString(source.title()))
                    .append(",\"url\":").append(jsonString(source.url()))
                    .append('}');
        }
        return sb.append(']').toString();
    }

    /**
     * 把「知识库命中的那几条」包成 JSON:
     * {@code [{"file":"常见问题.md","heading":"常见问题 > 退款政策","distance":0.13}]}。
     *
     * <p>和 {@link #sources(List)} 一样<b>不走 JSON 信封</b> —— 它是数组,不是一段文本,
     * 前端按 {@code event: knowledge} 单独解析。
     *
     * <p>⚠️ <b>distance 可能是 null</b>(关键词召回命中的块没算过向量距离)——
     * 那就写成 {@code null},前端显示成「字面命中」而不是「距离未知」。
     *
     * @param hits 命中的知识块
     * @return 可直接作为 SSE data 值的字符串
     */
    public static String knowledge(List<RagHitVO> hits) {
        if (hits == null || hits.isEmpty()) {
            return "[]";
        }
        StringBuilder sb = new StringBuilder("[");
        for (int i = 0; i < hits.size(); i++) {
            if (i > 0) {
                sb.append(',');
            }
            RagHitVO hit = hits.get(i);
            sb.append("{\"file\":").append(jsonString(hit.getOriginalFileName()))
                    .append(",\"heading\":").append(jsonString(hit.getHeading()))
                    .append(",\"distance\":");
            if (hit.getDistance() == null) {
                sb.append("null");
            } else {
                sb.append(hit.getDistance());
            }
            sb.append('}');
        }
        return sb.append(']').toString();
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
                    // ⚠️ 注释里也不能出现「单个反斜杠 + u」:Java 在词法分析之前就处理 Unicode 转义,会直接编译报错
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
