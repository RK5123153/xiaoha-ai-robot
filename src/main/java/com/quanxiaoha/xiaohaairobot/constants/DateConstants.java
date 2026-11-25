package com.quanxiaoha.xiaohaairobot.constants;

import java.time.ZoneId;
import java.time.format.DateTimeFormatter;

/**
 * 日期格式常量 —— 全局统一「日期长什么样」,别在各处各写一份 format 字符串。
 *
 * <p>被 {@code JacksonConfig} 用来配置 HTTP 响应里日期的序列化/反序列化格式。
 */
public interface DateConstants {

    /**
     * 展示时区(东八区)—— 全项目<b>只有这一个</b>时区常量。
     *
     * <p>两处用它:Jackson 序列化 LocalDateTime 时按它解释(见 {@code JacksonConfig}),
     * 以及把数据库里的 {@code Instant}(timestamptz)转成给人看的本地时间。
     *
     * <p>⚠️ <b>转换必须显式带时区</b>:{@code LocalDateTime.ofInstant(instant, zone)} 少了 zone
     * 就退化成机器默认时区 —— 服务器在 UTC 上跑的时候,同一个时间点会差 8 小时。
     */
    ZoneId DISPLAY_ZONE = ZoneId.of("Asia/Shanghai");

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
