package com.quanxiaoha.xiaohaairobot.tools;

import lombok.extern.slf4j.Slf4j;
import org.springframework.ai.tool.annotation.Tool;
import org.springframework.stereotype.Component;

import java.time.LocalDate;
import java.time.ZoneId;
import java.time.ZonedDateTime;
import java.time.format.DateTimeFormatter;
import java.time.format.TextStyle;
import java.util.Locale;

/**
 * 日期时间工具 —— 大模型的「知识截止」问题就靠它解决。
 *
 * <p>教程里问「今天是几号」模型答不上来,原因很直白:模型的训练数据有截止日期,
 * 而且它<b>根本没有「现在」这个概念</b>。把「取系统时间」这件事交给一个工具,
 * 模型就能拿到准确时间 —— 这就是 Function Call 最典型的用途。
 *
 * <p><b>{@code @Tool} 的 description 是这个功能的核心</b>:
 * 模型完全靠这段自然语言判断「什么时候该调这个工具」,写得含糊(比如只写「日期工具」),
 * 模型就可能不调;写清楚了(「现在是几点」「今天几号」),它才会调。
 *
 * <p>⚠️ 方法必须是 {@code public}:Spring AI 用反射扫 {@code @Tool} 方法,
 * 非 public 的方法在某些环境下拿不到(教程里的示例方法没写修饰符,这里显式写 public)。
 */
@Slf4j
@Component
public class DateTimeTools implements AiTool {

    /** 日期时间的输出格式:2026年11月16日 11:31:52 */
    private static final DateTimeFormatter DATE_TIME_FORMAT =
            DateTimeFormatter.ofPattern("yyyy年MM月dd日 HH:mm:ss");

    /** 日期的输出格式:2026年11月16日 */
    private static final DateTimeFormatter DATE_FORMAT =
            DateTimeFormatter.ofPattern("yyyy年MM月dd日");

    @Override
    public String toolName() {
        return "datetime";
    }

    @Override
    public String toolDescription() {
        return "查询当前的日期和时间(精确到秒,含星期几和时区)";
    }

    @Override
    public String toolLabel() {
        return "日期时间";
    }

    /**
     * 获取当前日期和时间。
     *
     * <p>返回的是给人看的中文句子,不是 ISO 串 —— 模型拿到后可以直接复述给用户,
     * 不用再做一次「把 2026-11-16T11:31:52 翻译成中文」的转换(这一步模型经常做错)。
     */
    @Tool(description = """
            获取当前的日期和时间(精确到秒,包含星期几和时区)。
            当用户问「现在是几点」「今天是几号」「今天星期几」「今天日期是什么」这类问题时,
            调用这个工具获取准确时间,不要凭记忆回答 —— 你的知识有截止日期,不知道「现在」是哪天。""")
    public String getCurrentDateTime() {
        ZonedDateTime now = ZonedDateTime.now(ZoneId.systemDefault());
        String text = now.format(DATE_TIME_FORMAT)
                + "(" + weekdayOf(now) + ",时区 " + now.getZone().getId() + ")";
        log.info("[tool] datetime.getCurrentDateTime -> {}", text);
        return text;
    }

    /**
     * 获取今天的日期(不含时间)。
     *
     * <p>单独拆一个方法是因为模型问「今天几号」时不需要精确到秒,
     * 少一段无关信息能让它更干脆地回答。
     */
    @Tool(description = """
            获取今天的日期(只到天,不含时间,含星期几)。
            当用户只问「今天几号」「今天日期」「今天星期几」时调用这个工具。""")
    public String getCurrentDate() {
        LocalDate today = LocalDate.now(ZoneId.systemDefault());
        String text = today.format(DATE_FORMAT) + "(" + weekdayOf(today) + ")";
        log.info("[tool] datetime.getCurrentDate -> {}", text);
        return text;
    }

    /** 星期几的中文名:星期一 —— 用 Locale.CHINA 拿到的是「星期一」而不是「MONDAY」 */
    private static String weekdayOf(LocalDate date) {
        return date.getDayOfWeek().getDisplayName(TextStyle.FULL, Locale.CHINA);
    }

    private static String weekdayOf(ZonedDateTime time) {
        return time.getDayOfWeek().getDisplayName(TextStyle.FULL, Locale.CHINA);
    }
}
