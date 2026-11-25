package com.quanxiaoha.xiaohaairobot.utils;

import com.quanxiaoha.xiaohaairobot.constants.DateConstants;

import java.time.Instant;
import java.time.LocalDateTime;

/**
 * 时间转换 —— {@code Instant}(时间点)和 {@code LocalDateTime}(本地墙上时间)之间的换算。
 *
 * <p><b>为什么要有这一层</b>:库里存的是 {@code timestamptz},DO 层只能用 {@link Instant}
 * (pgjdbc 拒绝把它转成 {@code LocalDateTime});但<b>给人看</b>的时间是本地墙上时间
 * (东八区),API 出参用 {@code LocalDateTime},序列化成 {@code 2026-11-25 09:28:05}。
 *
 * <p>⚠️ <b>换算必须显式带时区</b>(用 {@link DateConstants#DISPLAY_ZONE}):
 * {@code Instant} 自己不带时区,不指定就按机器默认时区算 —— 服务器换台时区部署,
 * 同一批消息显示出来的时间就变了(差 8 小时)。
 */
public final class DateTimeUtil {

    private DateTimeUtil() {
    }

    /**
     * 时间点 → 东八区本地时间。
     *
     * @param instant 时间点(可传 null)
     * @return 本地时间;入参为 null 时返回 null
     */
    public static LocalDateTime toLocalDateTime(Instant instant) {
        return (instant == null) ? null : LocalDateTime.ofInstant(instant, DateConstants.DISPLAY_ZONE);
    }

    /**
     * 东八区本地时间 → 时间点。
     *
     * @param localDateTime 本地时间(可传 null)
     * @return 时间点;入参为 null 时返回 null
     */
    public static Instant toInstant(LocalDateTime localDateTime) {
        return (localDateTime == null) ? null : localDateTime.atZone(DateConstants.DISPLAY_ZONE).toInstant();
    }
}
