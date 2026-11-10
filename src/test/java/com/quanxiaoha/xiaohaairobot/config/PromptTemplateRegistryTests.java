package com.quanxiaoha.xiaohaairobot.config;

import com.quanxiaoha.xiaohaairobot.config.PromptTemplateRegistry.MissingVariableException;
import com.quanxiaoha.xiaohaairobot.config.PromptTemplateRegistry.TemplateNotFoundException;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * {@link PromptTemplateRegistry} 的单元测试 —— <b>不起 Spring 上下文,不烧 token</b>。
 *
 * <p>模板文件在 {@code src/main/resources/prompts/},测试运行时就在 classpath 上,
 * 所以能直接验证「启动期扫描 → 解析占位符 → 渲染 → 别名补齐」这条链路。
 */
class PromptTemplateRegistryTests {

    /** 造一个带别名配置的仓库 */
    private static PromptTemplateRegistry registry(Map<String, Map<String, String>> aliases) {
        PromptTemplateProperties properties = new PromptTemplateProperties();
        properties.setAliases(aliases);
        return new PromptTemplateRegistry(properties);
    }

    @Test
    @DisplayName("启动期把 classpath:prompts/ 下的模板都加载进来")
    void loadsTemplatesFromClasspath() {
        PromptTemplateRegistry registry = registry(Map.of());

        assertTrue(registry.names().contains("code-assistant"), "应该加载到 code-assistant.st");
        assertTrue(registry.names().contains("translator"), "应该加载到 translator.st");
    }

    @Test
    @DisplayName("从模板正文里解析出占位符名")
    void parsesVariableNames() {
        PromptTemplateRegistry registry = registry(Map.of());

        assertEquals(List.of("lang", "description"),
                registry.get("code-assistant").variables());
        assertEquals(List.of("sourceLang", "targetLang", "text"),
                registry.get("translator").variables());
    }

    @Test
    @DisplayName("变量填进占位符,渲染出最终提示词")
    void rendersTemplate() {
        PromptTemplateRegistry registry = registry(Map.of());

        String rendered = registry.render("code-assistant",
                Map.of("lang", "Java", "description", "编写一个冒泡排序"));

        assertTrue(rendered.contains("资深 Java 开发工程师"), "占位符 {lang} 应该被替换");
        assertTrue(rendered.contains("编写一个冒泡排序"), "占位符 {description} 应该被替换");
        assertFalse(rendered.contains("{lang}"), "渲染后不该再有占位符");
        assertFalse(rendered.contains("{description}"), "渲染后不该再有占位符");
    }

    @Test
    @DisplayName("别名参数能填上变量:传 message 也能填 {description}")
    void aliasFillsVariable() {
        PromptTemplateRegistry registry = registry(
                Map.of("code-assistant", Map.of("description", "message")));

        String rendered = registry.render("code-assistant",
                Map.of("lang", "Java", "message", "编写一个冒泡排序"));

        assertTrue(rendered.contains("编写一个冒泡排序"));
    }

    @Test
    @DisplayName("同名参数优先于别名")
    void sameNameWinsOverAlias() {
        PromptTemplateRegistry registry = registry(
                Map.of("code-assistant", Map.of("description", "message")));

        Map<String, Object> resolved = registry.resolve("code-assistant",
                Map.of("lang", "Java", "message", "来自别名的值", "description", "来自同名的值"));

        assertEquals("来自同名的值", resolved.get("description"));
    }

    @Test
    @DisplayName("缺变量时抛 MissingVariableException,并说清缺哪个")
    void missingVariableThrows() {
        PromptTemplateRegistry registry = registry(Map.of());

        MissingVariableException ex = assertThrows(MissingVariableException.class,
                () -> registry.render("code-assistant", Map.of("lang", "Java")));

        assertTrue(ex.getMessage().contains("description"), "错误信息里要点名缺哪个变量");
    }

    @Test
    @DisplayName("模板不存在时抛 TemplateNotFoundException,并列出可用模板")
    void unknownTemplateThrows() {
        PromptTemplateRegistry registry = registry(Map.of());

        TemplateNotFoundException ex = assertThrows(TemplateNotFoundException.class,
                () -> registry.render("no-such-template", Map.of()));

        assertTrue(ex.getMessage().contains("code-assistant"), "错误信息里要列出可用模板");
    }
}
