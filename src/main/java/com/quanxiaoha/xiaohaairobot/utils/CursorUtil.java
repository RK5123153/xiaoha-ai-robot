package com.quanxiaoha.xiaohaairobot.utils;

import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.Base64;

/**
 * 游标编解码 —— 把「上一页最后一条的排序锚点」编成一个不透明的字符串。
 *
 * <p><b>为什么用游标而不是页码</b>(offset 分页的老毛病):
 * <ul>
 *   <li><b>新消息会把页码顶歪</b>:offset 分页按「第几条」定位,聊天是<b>只追加</b>的,
 *       用户正往上翻历史时来了一条新消息,第 1 页就多了一条,后面每页的内容都顺移一格 ——
 *       前端会看到<b>重复</b>的消息。游标按「锚点行」定位,新消息插在前面不影响它。</li>
 *   <li><b>越翻越慢</b>:{@code OFFSET 5000} 要先把前 5000 行走一遍才能取到数据,
 *       页码越大越慢;游标每页都是「从锚点继续往后走」,代价恒定。</li>
 *   <li><b>不用再算总数</b>:offset 分页为了给前端「共几页」得额外跑一条 COUNT(*)。</li>
 * </ul>
 *
 * <p><b>锚点是什么</b>:排序用的那一列 + 它的值。本项目的消息列表按
 * {@code (create_time, id)} 排序,所以锚点 = (发布时间, 消息 ID)。
 * 时间戳<b>精确到微秒</b>(PG 的 timestamptz 就是这个精度)——
 * ⚠️ 别偷懒只存毫秒:同一轮问答的两条消息时间戳<b>完全相同</b>(见 {@code ChatMessageDO}),
 * 截断到毫秒会让锚点偏掉,结果就是<b>漏一条消息</b>。
 */
public final class CursorUtil {

    /** 锚点里的分隔符 */
    private static final char SEPARATOR = ':';

    private CursorUtil() {
    }

    /**
     * 把锚点编成游标串 —— Base64URL(去掉 padding),对前端就是不透明的一串字符。
     *
     * @param sortKey 排序键(本项目是消息的发布时间)
     * @param id      同一排序键下的次序(本项目是消息 ID)
     * @return 游标串
     */
    public static String encode(Instant sortKey, long id) {
        if (sortKey == null) {
            throw new IllegalArgumentException("游标的排序键不能为空");
        }
        // 微秒精度:秒 * 1e6 + 纳秒 / 1000
        long micros = sortKey.getEpochSecond() * 1_000_000L + sortKey.getNano() / 1_000L;
        String raw = micros + String.valueOf(SEPARATOR) + id;
        return Base64.getUrlEncoder().withoutPadding().encodeToString(raw.getBytes(StandardCharsets.UTF_8));
    }

    /**
     * 解游标 —— 格式不对就抛 {@link IllegalArgumentException}(调用方转成 400)。
     *
     * <p>⚠️ <b>解不出来必须报错,不能当成「没有游标」</b>:悄悄退回第一页的话,
     * 前端会以为拿到的是「下一页」,实际是最新的一页 —— 历史消息直接重复。
     *
     * @param cursor 游标串
     * @return 锚点
     */
    public static Anchor decode(String cursor) {
        if (cursor == null || cursor.isBlank()) {
            throw new IllegalArgumentException("游标不能为空");
        }
        String raw;
        try {
            raw = new String(Base64.getUrlDecoder().decode(cursor.trim()), StandardCharsets.UTF_8);
        } catch (IllegalArgumentException e) {
            throw new IllegalArgumentException("游标格式非法");
        }
        int idx = raw.indexOf(SEPARATOR);
        if (idx <= 0 || idx == raw.length() - 1) {
            throw new IllegalArgumentException("游标格式非法");
        }
        long micros;
        long id;
        try {
            micros = Long.parseLong(raw.substring(0, idx));
            id = Long.parseLong(raw.substring(idx + 1));
        } catch (NumberFormatException e) {
            throw new IllegalArgumentException("游标格式非法");
        }
        // floorDiv/floorMod:负数时间戳(1970 年前)也不会算错
        long epochSecond = Math.floorDiv(micros, 1_000_000L);
        int nano = (int) (Math.floorMod(micros, 1_000_000L) * 1_000L);
        return new Anchor(Instant.ofEpochSecond(epochSecond, nano), id);
    }

    /**
     * 游标锚点 —— 「比这一行更早」的位置。
     *
     * @param sortKey 排序键
     * @param id      同一排序键下的次序
     */
    public record Anchor(Instant sortKey, long id) {
    }
}
