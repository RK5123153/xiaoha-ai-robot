package com.quanxiaoha.xiaohaairobot.constants;

import java.time.format.DateTimeFormatter;

/**
 * 日期格式常量 —— 全局统一「日期长什么样」,别在各处各写一份 format 字符串。
 *
 * <p>被 {@code JacksonConfig} 用来配置 HTTP 响应里日期的序列化/反序列化格式。
 */
public interface DateConstants {

    /** 年-月-日 时:分:秒 */
    DateTimeFormatter DATE_FORMAT_Y_M_D_H_M_S = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss");

    /** 年-月-日 */
    DateTimeFormatter DATE_FORMAT_Y_M_D = DateTimeFormatter.ofPattern("yyyy-MM-dd");

    /** 月-日 */
    DateTimeFormatter DATE_FORMAT_M_D = DateTimeFormatter.ofPattern("MM-dd");

    /** 时:分:秒 */
    DateTimeFormatter DATE_FORMAT_H_M_S = DateTimeFormatter.ofPattern("HH:mm:ss");

    /** 时:分 */
    DateTimeFormatter DATE_FORMAT_H_M = DateTimeFormatter.ofPattern("HH:mm");

    /** 年-月 */
    DateTimeFormatter DATE_FORMAT_Y_M = DateTimeFormatter.ofPattern("yyyy-MM");
}
