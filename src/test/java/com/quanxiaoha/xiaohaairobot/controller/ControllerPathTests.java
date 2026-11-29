package com.quanxiaoha.xiaohaairobot.controller;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.config.BeanDefinition;
import org.springframework.context.annotation.ClassPathScanningCandidateComponentProvider;
import org.springframework.core.annotation.AnnotatedElementUtils;
import org.springframework.core.type.filter.AnnotationTypeFilter;
import org.springframework.stereotype.Controller;
import org.springframework.web.bind.annotation.RequestMapping;

import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 接口路径的规矩:<b>一个接口只留一个路径</b>。
 *
 * <p>⚠️ <b>为什么盯着这件事</b>:同一个操作挂着两条路径(比如 {@code /file/upload-chunk}
 * 和 {@code /file/chunk})看着像「多给了个兼容」,实际有三个坏处:
 * <ol>
 *   <li>接口文档(Scalar / OpenAPI)里<b>凭空多出一倍的条目</b>,用的人不知道该用哪条;</li>
 *   <li>两个路径指向同一个方法,但<b>文档里看不出哪个是正统的</b>;</li>
 *   <li>前端 / 别的调用方各挑一个,时间久了就分不清哪个是「在用的」那个。</li>
 * </ol>
 * 所以规矩是:<b>只留一个,并且在那个方法的注释里说清楚为什么是它</b>。
 *
 * <p>⚠️ <b>纯反射,不启 Spring 上下文</b>(本项目的单测约定:不起 Spring、不连 Cassandra、不烧 token)。
 * ⚠️ <b>要用 {@link AnnotatedElementUtils} 而不是原生反射</b>:
 *    {@code @PostMapping("/x")} 本身不是 {@code RequestMapping},
 *    路径写在它自己的 {@code value} 上、原生反射只能看到空的 meta 注解 ——
 *    用 Spring 的「合并注解」才拿得到真正的路径。
 */
class ControllerPathTests {

    /** 扫哪个包 */
    private static final String BASE_PACKAGE = "com.quanxiaoha.xiaohaairobot";

    @Test
    @DisplayName("没有哪个接口挂着多个路径(一个接口只留一个路径)")
    void noControllerMapsMultiplePaths() throws Exception {
        List<String> offenders = new ArrayList<>();

        // 只扫 @Controller / @RestController;默认过滤器关掉,免得把 @Component 也捞进来
        ClassPathScanningCandidateComponentProvider scanner =
                new ClassPathScanningCandidateComponentProvider(false);
        scanner.addIncludeFilter(new AnnotationTypeFilter(Controller.class));

        for (BeanDefinition definition : scanner.findCandidateComponents(BASE_PACKAGE)) {
            Class<?> clazz = Class.forName(definition.getBeanClassName());
            // 类上的 @RequestMapping 也算:它会给这个类里的每个接口都加一条前缀
            check(clazz.getAnnotation(RequestMapping.class), clazz.getSimpleName(), offenders);
            for (Method method : clazz.getDeclaredMethods()) {
                check(AnnotatedElementUtils.findMergedAnnotation(method, RequestMapping.class),
                        clazz.getSimpleName() + "#" + method.getName(), offenders);
            }
        }

        assertTrue(offenders.isEmpty(),
                "这些接口挂了多个路径(一个接口只留一个路径,理由写在方法注释里):" + offenders);
    }

    /** 取出路径数组,多于一个就记下来 */
    private void check(RequestMapping mapping, String where, List<String> offenders) {
        if (mapping == null) {
            return;
        }
        String[] paths = mapping.path().length > 0 ? mapping.path() : mapping.value();
        if (paths.length > 1) {
            offenders.add(where + " → " + Arrays.toString(paths));
        }
    }
}
