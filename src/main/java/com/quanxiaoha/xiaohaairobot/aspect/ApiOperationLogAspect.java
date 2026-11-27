package com.quanxiaoha.xiaohaairobot.aspect;

import com.quanxiaoha.xiaohaairobot.utils.JsonUtil;
import lombok.extern.slf4j.Slf4j;
import org.aspectj.lang.ProceedingJoinPoint;
import org.aspectj.lang.annotation.Around;
import org.aspectj.lang.annotation.Aspect;
import org.aspectj.lang.annotation.Pointcut;
import org.aspectj.lang.reflect.MethodSignature;
import org.springframework.stereotype.Component;
import org.springframework.web.multipart.MultipartFile;

import java.lang.reflect.Method;
import java.util.Arrays;
import java.util.stream.Collectors;

/**
 * 接口出入参日志切面 —— 打印「请求开始 / 请求结束(耗时)」。
 *
 * <p>切点是 {@link ApiOperationLog} 注解:加了注解的方法才会被织入,没加的接口一行日志都不会多。
 *
 * <p>⚠️ 比教程里的版本多了三处兜底,都是踩过的坑:
 * <ol>
 *   <li><b>序列化失败不能把请求搞挂</b>:入参里可能有循环引用 / 第三方对象 / SSE 这种特殊返回值,
 *       Jackson 序列化会抛异常 —— 原来那样写,一个转不了 JSON 的参数就能让整个接口 500。
 *       现在转不了就退回 {@code toString()},再不行只打类型名。</li>
 *   <li><b>异常也要记耗时</b>:只在成功时打「请求结束」的话,出错的请求在日志里只有开始没有结束,
 *       排查时看不出它卡了多久。现在异常路径也打一条,并把异常原样抛出去(交给全局异常处理器)。</li>
 *   <li><b>超长内容要截断</b>:不截断的话一个几万字的正文能把日志刷爆。</li>
 * </ol>
 */
@Aspect
@Component
@Slf4j
public class ApiOperationLogAspect {

    /** 单条日志里入参/出参最多留多少字 */
    private static final int MAX_PAYLOAD_LENGTH = 2000;

    /** 以自定义的 @ApiOperationLog 注解为切点:凡是加了这个注解的方法,都会执行环绕中的代码 */
    @Pointcut("@annotation(com.quanxiaoha.xiaohaairobot.aspect.ApiOperationLog)")
    public void apiOperationLog() {
    }

    /**
     * 环绕:切点前后分别打印入参 / 出参,并记录耗时。
     *
     * @param joinPoint 切点
     * @return 切点方法的返回值(原样返回,不改业务语义)
     */
    @Around("apiOperationLog()")
    public Object doAround(ProceedingJoinPoint joinPoint) throws Throwable {
        long startTime = System.currentTimeMillis();

        String className = joinPoint.getTarget().getClass().getSimpleName();
        String methodName = joinPoint.getSignature().getName();
        String description = getApiOperationLogDescription(joinPoint);

        // 入参转 JSON:每个参数单独转,某一个转不了不影响其它的
        String argsJsonStr = Arrays.stream(joinPoint.getArgs())
                .map(this::safeToJson)
                .collect(Collectors.joining(", "));

        log.info("====== 请求开始: [{}], 入参: {}, 请求类: {}, 请求方法: {} =================================== ",
                description, argsJsonStr, className, methodName);

        Object result;
        try {
            result = joinPoint.proceed();
        } catch (Throwable e) {
            // 异常路径也要记一笔耗时,否则日志里只有「开始」没有「结束」,看不出卡了多久
            log.warn("====== 请求异常: [{}], 耗时: {}ms, 异常: {}: {} =================================== ",
                    description, System.currentTimeMillis() - startTime,
                    e.getClass().getSimpleName(), e.getMessage());
            throw e;
        }

        log.info("====== 请求结束: [{}], 耗时: {}ms, 出参: {} =================================== ",
                description, System.currentTimeMillis() - startTime, safeToJson(result));

        return result;
    }

    /**
     * 取注解上的功能描述。
     *
     * <p>⚠️ 判空返回空串:注解可能写在接口上、而实现类的方法上没有(反射按实现类方法取注解就拿不到),
     * 直接 {@code .description()} 会 NPE,把请求搞挂。
     */
    private String getApiOperationLogDescription(ProceedingJoinPoint joinPoint) {
        MethodSignature signature = (MethodSignature) joinPoint.getSignature();
        Method method = signature.getMethod();
        ApiOperationLog apiOperationLog = method.getAnnotation(ApiOperationLog.class);
        return (apiOperationLog == null) ? "" : apiOperationLog.description();
    }

    /**
     * 转 JSON 字符串 —— <b>转不了不能把请求搞挂</b>。
     *
     * @param obj 任意对象(可能是 null)
     * @return JSON 字符串;转不了时退回 toString(),再不行只给类型名
     */
    private String safeToJson(Object obj) {
        if (obj == null) {
            return "null";
        }
        // ⚠️ MultipartFile 单独处理:交给 Jackson 会把 getBytes() 整个序列化成 base64 ——
        //    一个 10MB 的文件就是 13MB 的字符串,而且截断是在序列化<b>之后</b>才做的,救不了。
        //    文件上传接口的入参必须走这条分支。
        if (obj instanceof MultipartFile file) {
            return "MultipartFile{name=" + file.getName()
                    + ", originalFilename=" + file.getOriginalFilename()
                    + ", size=" + file.getSize()
                    + ", contentType=" + file.getContentType() + "}";
        }
        try {
            return truncate(JsonUtil.toJsonString(obj));
        } catch (RuntimeException e) {
            // Jackson 转不了(循环引用 / 没有 getter 的第三方对象 / SSE 这类特殊返回值)
            try {
                return truncate(String.valueOf(obj)) + " (转 JSON 失败:" + e.getClass().getSimpleName() + ")";
            } catch (RuntimeException ignored) {
                return obj.getClass().getName() + " (转 JSON 失败)";
            }
        }
    }

    /** 超长截断(避免一个几万字的正文把日志刷爆) */
    private static String truncate(String text) {
        if (text == null) {
            return "null";
        }
        if (text.length() <= MAX_PAYLOAD_LENGTH) {
            return text;
        }
        return text.substring(0, MAX_PAYLOAD_LENGTH) + "…(已截断,共 " + text.length() + " 字)";
    }
}
