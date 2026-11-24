package com.quanxiaoha.xiaohaairobot.utils;

/**
 * 字符串工具类 —— 摘要截取这类小工具都放这儿。
 *
 * <p>⚠️ 摘要截取<b>只有这一处实现</b>:新建对话({@code POST /chat/new})和「首轮对话时补建会话头」
 * 都调它,否则会话列表里会出现「有的摘要 20 字、有的 200 字」的不一致。
 */
public final class StringUtil {

    /** 截断了就补这个省略号(和会话列表里已有的摘要保持一致) */
    public static final String ELLIPSIS = "…";

    private StringUtil() {
    }

    /**
     * 截取文本的前若干字作为摘要 —— 超长就截断并补省略号,不足则原样返回(去掉首尾空白)。
     *
     * <p>⚠️ <b>结果长度不会超过 maxLength</b>:要加省略号时先少留一个字,不然摘要会比上限多一个字符,
     * 写进定长列(varchar)就报「value too long」。
     *
     * <p>用 {@code strip()} 而不是 {@code trim()}:{@code trim()} 只认 ASCII 空白,
     * 全角空格(U+3000)去不掉,摘要开头会留一个空格。
     *
     * @param text      原文(可以是 null)
     * @param maxLength 最多保留多少字(小于等于 0 时返回空串)
     * @return 摘要文本;原文为空时返回空串(不会是 null)
     */
    public static String truncate(String text, int maxLength) {
        if (text == null || text.isBlank() || maxLength <= 0) {
            return "";
        }
        String trimmed = text.strip();
        if (trimmed.length() <= maxLength) {
            return trimmed;
        }
        if (maxLength == 1) {
            // 只留得下一个字的位置 → 全给省略号
            return ELLIPSIS;
        }
        return trimmed.substring(0, maxLength - 1) + ELLIPSIS;
    }
}
