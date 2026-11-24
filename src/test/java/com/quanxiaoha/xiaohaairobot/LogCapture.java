package com.quanxiaoha.xiaohaairobot;

import org.apache.logging.log4j.Level;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.core.LogEvent;
import org.apache.logging.log4j.core.LoggerContext;
import org.apache.logging.log4j.core.appender.AbstractAppender;
import org.apache.logging.log4j.core.config.Configuration;
import org.apache.logging.log4j.core.config.LoggerConfig;
import org.apache.logging.log4j.core.config.Property;

import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.stream.Collectors;

/**
 * 测试用的日志捕获器 —— 把某个 logger 下的日志收进内存,断言「日志里到底写了什么」。
 *
 * <p>项目自己的 log4j2.xml 里,本项目的包是 DEBUG 级(dev)/ INFO 级(prod),
 * 断言「某条内容只出现在 DEBUG、不出现在 INFO」时必须能把级别放下来,所以这里
 * 临时把 logger 的级别改成 DEBUG,测完还原。
 */
public final class LogCapture implements AutoCloseable {

    private static final String APPENDER_NAME = "test-capturing-appender";

    private final LoggerContext context;

    private final LoggerConfig loggerConfig;

    private final Level originalLevel;

    private final CapturingAppender appender = new CapturingAppender();

    public LogCapture(String loggerName) {
        this.context = (LoggerContext) LogManager.getContext(false);
        Configuration configuration = this.context.getConfiguration();
        this.loggerConfig = configuration.getLoggerConfig(loggerName);
        this.originalLevel = this.loggerConfig.getLevel();
        // 放低一级,DEBUG 的内容才抓得到
        this.loggerConfig.setLevel(Level.DEBUG);
        this.appender.start();
        configuration.addAppender(this.appender);
        this.loggerConfig.addAppender(this.appender, Level.DEBUG, null);
        this.context.updateLoggers();
    }

    /** 某个级别上的全部日志文本 */
    public String textOf(Level level) {
        return this.appender.messages.stream()
                .filter(e -> e.level() == level)
                .map(Captured::text)
                .collect(Collectors.joining("\n"));
    }

    @Override
    public void close() {
        this.loggerConfig.removeAppender(APPENDER_NAME);
        this.loggerConfig.setLevel(this.originalLevel);
        this.context.updateLoggers();
        this.appender.stop();
    }

    /** 一条被捕获的日志 */
    private record Captured(Level level, String text) {
    }

    /** 把日志事件攒在内存里的 appender */
    private static final class CapturingAppender extends AbstractAppender {

        private final List<Captured> messages = new CopyOnWriteArrayList<>();

        private CapturingAppender() {
            super(APPENDER_NAME, null, null, false, Property.EMPTY_ARRAY);
        }

        @Override
        public void append(LogEvent event) {
            this.messages.add(new Captured(event.getLevel(), event.getMessage().getFormattedMessage()));
        }
    }
}
