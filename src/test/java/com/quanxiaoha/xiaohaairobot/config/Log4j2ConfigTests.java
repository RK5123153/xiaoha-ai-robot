package com.quanxiaoha.xiaohaairobot.config;

import org.apache.logging.log4j.core.config.Configurator;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.slf4j.MDC;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;

/**
 * {@code log4j2.xml} 的行为测试 —— 只测「日志落到哪个文件、什么级别能进」。
 *
 * <p>不起 Spring 上下文、不连数据库、不烧 token:直接按项目里的那份 log4j2.xml 跑。
 *
 * <p>⚠️ 用 {@code -DLOG_DIR}(系统属性)把日志目录指到临时目录,免得测试把日志写进项目的 ./logs。
 * 这个覆盖能力本身就是被测的一部分 —— 生产环境靠它换目录。
 *
 * <p>⚠️ 文件写入是异步的(<code>&lt;Async&gt;</code> 走后台线程),所以断言前得等一小会儿,
 * 不能 log 完立刻读文件。
 */
class Log4j2ConfigTests {

    private static final Logger log = LoggerFactory.getLogger(Log4j2ConfigTests.class);

    /** 本次测试用的唯一标记 —— 用来数「这条日志被写了几遍」 */
    private static final String UNIQUE_MARKER = "log4j2-test-unique-marker";

    @TempDir
    Path logDir;

    private Path applicationLog;

    private Path errorLog;

    @BeforeEach
    void setUp() {
        // 先定目录,再让 Log4j2 解析配置 —— 顺序反了的话配置里就已经把旧目录写死了
        System.setProperty("LOG_DIR", logDir.toString());

        // 先打一条:让 Log4j2 完成初始化。
        // reconfigure() 依赖 LoggerContext 上已有 configurationSource,一个日志都没打过的话它是 null,
        // reconfigure() 会空转(日志还留在默认的 ./logs 里,断言就废了)。
        log.info("[log4j2-test] 初始化");

        // 重新解析一遍配置 —— 上面的初始化可能发生在别的测试里(那时还没设 LOG_DIR),
        // 不重解析的话日志会落到旧的目录去。
        Configurator.reconfigure();

        applicationLog = logDir.resolve("application.log");
        errorLog = logDir.resolve("error.log");
    }

    @AfterEach
    void tearDown() {
        // 还原成默认的 ./logs,别把后面的测试(以及 IDEA 里跑的单测)引到临时目录去
        System.clearProperty("LOG_DIR");
        Configurator.reconfigure();
    }

    @Test
    @DisplayName("日志目录能被 -DLOG_DIR 换掉(生产靠它指到挂载卷)")
    void logDirIsOverridable() throws Exception {
        log.info("[log4j2-test] 落到临时目录里的一行");

        awaitContains(applicationLog, "落到临时目录里的一行");
        assertTrue(Files.isDirectory(logDir), "临时日志目录应该存在");
    }

    @Test
    @DisplayName("ERROR 进 error.log;INFO 只进 application.log")
    void errorLogOnlyGetsErrors() throws Exception {
        log.info("[log4j2-test] 一条普通信息 info-marker");
        log.error("[log4j2-test] 一条错误信息 error-marker");

        awaitContains(applicationLog, "info-marker");
        awaitContains(applicationLog, "error-marker");
        awaitContains(errorLog, "error-marker");

        assertFalse(read(errorLog).contains("info-marker"),
                "error.log 只该收 ERROR 及以上 —— INFO 不该进来");
    }

    @Test
    @DisplayName("同一条日志只写一遍(Logger 挂了 AppenderRef,additivity 必须是 false)")
    void noDuplicateWrites() throws Exception {
        log.info("[log4j2-test] 唯一标记 {}", UNIQUE_MARKER);

        awaitContains(applicationLog, UNIQUE_MARKER);

        assertEquals(1, countOccurrences(read(applicationLog), UNIQUE_MARKER),
                "同一条日志被写了两遍 —— 检查 <Logger> 的 additivity 是不是写成了 true");
    }

    @Test
    @DisplayName("日志行里带上 MDC 的 traceId(一个请求的日志靠它串起来)")
    void traceIdAppearsInLogLine() throws Exception {
        MDC.put("traceId", "trace-id-for-test");
        try {
            log.info("[log4j2-test] 带 traceId 的一行");
        } finally {
            MDC.remove("traceId");
        }

        awaitContains(applicationLog, "trace-id-for-test");
    }

    // ────────────────────────── 内部方法 ──────────────────────────

    /**
     * 等文件里出现某段内容 —— 异步写入,写完要一会儿。
     *
     * @param file   日志文件
     * @param needle 要等的内容
     */
    private static void awaitContains(Path file, String needle) throws IOException, InterruptedException {
        Instant deadline = Instant.now().plus(Duration.ofSeconds(10));
        while (Instant.now().isBefore(deadline)) {
            if (Files.exists(file) && read(file).contains(needle)) {
                return;
            }
            Thread.sleep(50);
        }
        fail("等了 10 秒,文件 " + file + " 里还是找不到 \"" + needle + "\"。当前内容:\n" + read(file));
    }

    /** 读文件;文件还不存在就当空串 */
    private static String read(Path file) {
        try {
            return Files.exists(file) ? Files.readString(file, StandardCharsets.UTF_8) : "";
        } catch (IOException e) {
            return "";
        }
    }

    /** 数一段内容在文件里出现了几次 */
    private static int countOccurrences(String text, String needle) {
        int count = 0;
        int index = text.indexOf(needle);
        while (index >= 0) {
            count++;
            index = text.indexOf(needle, index + needle.length());
        }
        return count;
    }
}
