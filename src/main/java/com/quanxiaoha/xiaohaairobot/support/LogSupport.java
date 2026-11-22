package com.quanxiaoha.xiaohaairobot.support;

/**
 * 日志小工具 —— 长文本截断,统一 6 个控制器各自一份的 {@code abbr()} 实现。
 */
public final class LogSupport {

    /** 默认截断长度(字符) */
    public static final int DEFAULT_ABBR_LENGTH = 32;

    private LogSupport() {
    }

    /**
     * 截断过长文本,避免把整个提示词/回答刷进日志。
     *
     * @param text 原文
     * @return 截断后的文本(超长时结尾加 "...")
     */
    public static String abbr(String text) {
        return abbr(text, DEFAULT_ABBR_LENGTH);
    }

    /**
     * 截断过长文本。
     *
     * @param text 原文
     * @param max  最大长度
     * @return 截断后的文本(超长时结尾加 "...")
     */
    public static String abbr(String text, int max) {
        if (text == null) {
            return "";
        }
        return text.length() <= max ? text : text.substring(0, max) + "...";
    }
}
