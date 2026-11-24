package com.quanxiaoha.xiaohaairobot.aspect;

import java.lang.annotation.Documented;
import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;

/**
 * 日志切面注解 —— 加在控制器方法上,切面就会打印这个接口的入参、出参和耗时。
 *
 * <p>⚠️ 只给<b>入参/出参都很小</b>的接口加:聊天接口的正文动辄几万字,
 * 打出来能把日志刷爆(切面里虽然截断了,但正文仍然先被完整序列化了一遍)。
 */
@Retention(RetentionPolicy.RUNTIME)
@Target({ElementType.METHOD})
@Documented
public @interface ApiOperationLog {

    /**
     * API 功能描述(日志里显示,比如「查询会话历史」)。
     */
    String description() default "";
}
