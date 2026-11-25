package com.quanxiaoha.xiaohaairobot.config;

import com.quanxiaoha.xiaohaairobot.constants.DateConstants;
import org.springframework.boot.jackson.autoconfigure.JsonMapperBuilderCustomizer;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.SerializationFeature;
import tools.jackson.databind.ext.javatime.deser.LocalDateDeserializer;
import tools.jackson.databind.ext.javatime.deser.LocalDateTimeDeserializer;
import tools.jackson.databind.ext.javatime.deser.LocalTimeDeserializer;
import tools.jackson.databind.ext.javatime.deser.YearMonthDeserializer;
import tools.jackson.databind.ext.javatime.ser.LocalDateSerializer;
import tools.jackson.databind.ext.javatime.ser.LocalDateTimeSerializer;
import tools.jackson.databind.ext.javatime.ser.LocalTimeSerializer;
import tools.jackson.databind.ext.javatime.ser.YearMonthSerializer;
import tools.jackson.databind.module.SimpleModule;

import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.time.YearMonth;
import java.util.TimeZone;

/**
 * Jackson 配置 —— 统一 HTTP 响应里 JSON 的序列化规则。
 *
 * <p>⚠️ <b>Boot 4 用的是 Jackson 3</b>(包名 {@code tools.jackson.*},不是 {@code com.fasterxml.jackson.*}),
 * API 和 Jackson 2 差不少:序列化器叫 {@code ValueSerializer}、构建器在 {@code MapperBuilder} 上。
 * 项目里另外还有几处<b>自己 new 的 Jackson 2 mapper</b>({@code JsonSupport},用于读写本地 JSON 文件),
 * 那部分不受这个配置影响 —— 别以为改了这里,落盘的 JSON 格式也会跟着变。
 */
@Configuration
public class JacksonConfig {

    /**
     * 注册 Jackson 定制项。
     *
     * <p>注意这是 <b>Boot 4 / Jackson 3</b> 的写法(老项目是 {@code Jackson2ObjectMapperBuilderCustomizer})。
     */
    @Bean
    public JsonMapperBuilderCustomizer jsonMapperBuilderCustomizer() {
        return builder -> builder
                // 忽略未知属性:前端多传一个字段不该让整个请求 400
                .disable(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES)
                // 空对象也序列化(否则前端拿到 {} 不知道是「没数据」还是「序列化坏了」)
                .disable(SerializationFeature.FAIL_ON_EMPTY_BEANS)
                // 时区:本项目面向国内用户,统一按东八区(常量在 DateConstants,别再各处硬写字符串)
                .defaultTimeZone(TimeZone.getTimeZone(DateConstants.DISPLAY_ZONE))
                // 注册自定义的日期序列化、反序列化规则
                .addModule(javaTimeModule());
    }

    /**
     * 自定义日期格式化规则。
     *
     * <p>只覆盖 {@code LocalDateTime} / {@code LocalDate} / {@code LocalTime} / {@code YearMonth} 这四种;
     * {@code Instant}(本项目存库用的就是它)保持 Jackson 的默认格式(ISO-8601 带 Z),
     * 前端 {@code new Date(...)} 能直接解析,别去动它。
     */
    private SimpleModule javaTimeModule() {
        SimpleModule javaTimeModule = new SimpleModule();

        javaTimeModule.addSerializer(LocalDateTime.class,
                new LocalDateTimeSerializer(DateConstants.DATE_FORMAT_Y_M_D_H_M_S));
        javaTimeModule.addDeserializer(LocalDateTime.class,
                new LocalDateTimeDeserializer(DateConstants.DATE_FORMAT_Y_M_D_H_M_S));
        javaTimeModule.addSerializer(LocalDate.class,
                new LocalDateSerializer(DateConstants.DATE_FORMAT_Y_M_D));
        javaTimeModule.addDeserializer(LocalDate.class,
                new LocalDateDeserializer(DateConstants.DATE_FORMAT_Y_M_D));
        javaTimeModule.addSerializer(LocalTime.class,
                new LocalTimeSerializer(DateConstants.DATE_FORMAT_H_M_S));
        javaTimeModule.addDeserializer(LocalTime.class,
                new LocalTimeDeserializer(DateConstants.DATE_FORMAT_H_M_S));
        javaTimeModule.addSerializer(YearMonth.class,
                new YearMonthSerializer(DateConstants.DATE_FORMAT_Y_M));
        javaTimeModule.addDeserializer(YearMonth.class,
                new YearMonthDeserializer(DateConstants.DATE_FORMAT_Y_M));

        return javaTimeModule;
    }
}
