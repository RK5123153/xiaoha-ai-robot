package com.quanxiaoha.xiaohaairobot.support;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 「精确词」提取 —— 把用户问题里的<b>型号、错误码、版本号</b>这类词挑出来。
 *
 * <p>⚠️ <b>为什么需要它</b>:向量检索是按<b>语义</b>找相似的块的,
 * 而「A3052」和「A3053」在语义上几乎一样(就差一个数字),
 * embedding 把这两个词的向量算得几乎重合 —— 问「A3052 支持蓝牙吗」,
 * 召回的可能是 A3053 的那一条。用户看到的是一个「看着像、其实不对」的答案。
 *
 * <p>这类查询只能靠<b>字面匹配</b>兜住:问题里的 {@code A3052} 原封不动地出现在
 * 知识块里,那它就是对的。所以流程是:
 * <ol>
 *   <li>向量召回(语义) —— 负责「大概相关」的那些;</li>
 *   <li>关键词召回(字面) —— 负责「精确词对得上」的那些(见 {@code KeywordChunkSearch});</li>
 *   <li>两路结果融合(见 {@code RagService})。</li>
 * </ol>
 *
 * <p>⚠️ <b>只挑「字母 + 数字」混在一起的词</b>:纯数字(「89 元」「15 优惠券」)不是精确词 ——
 * 中文里数字太常见了,拿它做字面匹配会命中一堆无关的块。
 * 纯字母的词(「Spring」「蓝牙」)也不挑 —— 那是语义检索该干的活。
 */
public final class PreciseTermSupport {

    /**
     * 候选词:一段连续的 ASCII 字母 / 数字 / 下划线 / 点 / 横线。
     *
     * <p>⚠️ <b>点也在里面</b>:版本号({@code 3.x})、带点的型号({@code A3052.Pro})
     * 都靠它才能被完整地拎出来。
     */
    private static final Pattern TERM_PATTERN = Pattern.compile("[A-Za-z0-9][A-Za-z0-9_.\\-]*");

    /** 一次最多取几个词 —— 防止一句长问题里拎出十几个词,SQL 越写越长 */
    private static final int MAX_TERMS = 5;

    /** 词的最小长度 */
    private static final int MIN_LENGTH = 3;

    private PreciseTermSupport() {
    }

    /**
     * 从问题里提取精确词。
     *
     * @param question 用户的问题
     * @return 精确词(按出现顺序,已去重);没有就是空列表
     */
    public static List<String> extract(String question) {
        if (question == null || question.isBlank()) {
            return List.of();
        }
        // ⚠️ 用「小写形式」去重:A3052 和 a3052 在字面匹配时是同一个词,
        //    两个都拿去查 SQL 只会多跑一次条件,不会多召回东西
        Map<String, String> unique = new LinkedHashMap<>();
        Matcher matcher = TERM_PATTERN.matcher(question);
        while (matcher.find() && unique.size() < MAX_TERMS) {
            String term = matcher.group();
            if (term.length() < MIN_LENGTH) {
                continue;
            }
            if (!hasLetter(term) || !hasDigit(term)) {
                continue;
            }
            unique.putIfAbsent(normalize(term), term);
        }
        return new ArrayList<>(unique.values());
    }

    /**
     * 词的「归一化」形式 —— 用来去重(大小写不同的同一个词只留一个)。
     *
     * @param term 词
     * @return 小写形式
     */
    public static String normalize(String term) {
        return (term == null) ? "" : term.toLowerCase(Locale.ROOT);
    }

    /** 词里有字母吗 */
    private static boolean hasLetter(String term) {
        for (int i = 0; i < term.length(); i++) {
            char c = term.charAt(i);
            if ((c >= 'a' && c <= 'z') || (c >= 'A' && c <= 'Z')) {
                return true;
            }
        }
        return false;
    }

    /** 词里有数字吗 */
    private static boolean hasDigit(String term) {
        for (int i = 0; i < term.length(); i++) {
            char c = term.charAt(i);
            if (c >= '0' && c <= '9') {
                return true;
            }
        }
        return false;
    }
}
