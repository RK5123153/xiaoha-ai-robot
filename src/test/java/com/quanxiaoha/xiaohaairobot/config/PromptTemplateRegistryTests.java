package com.quanxiaoha.xiaohaairobot.config;

import com.quanxiaoha.xiaohaairobot.config.PromptTemplateRegistry.MissingVariableException;
import com.quanxiaoha.xiaohaairobot.config.PromptTemplateRegistry.RenderedSection;
import com.quanxiaoha.xiaohaairobot.config.PromptTemplateRegistry.RenderedTemplate;
import com.quanxiaoha.xiaohaairobot.config.PromptTemplateRegistry.TemplateDefinition;
import com.quanxiaoha.xiaohaairobot.config.PromptTemplateRegistry.TemplateNotFoundException;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.ai.chat.messages.Message;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * {@link PromptTemplateRegistry} 的单元测试 —— 不起 Spring 上下文,不烧 token。
 * <p>模板在 classpath 上,可直接验证扫描 → 解析 → 渲染 → 别名补齐这条链路。
 *
 * <p>⚠️ 本类对「模板一个都没扫到」特别敏感:模板是从 {@code target/classes/prompts/} 扫的,
 * 而那个目录会被 IntelliJ 和 Maven 同时写(两边共用同一个输出目录)。
 * 偶尔(改完代码立刻构建时最容易撞上)会出现「目录在、文件没了」,
 * 于是下面一堆用例一起报「模板不存在」—— 看着像代码坏了,其实是环境问题,重跑一次就好。
 * {@link #templatesScanned()} 这个断言就是为了把它变成一句人话。
 */
class PromptTemplateRegistryTests {

    @Test
    @DisplayName("模板目录扫到了东西(扫不到就是环境问题,不是代码问题 —— 重跑一次 mvn test 即可)")
    void templatesScanned() {
        PromptTemplateRegistry registry = registry(Map.of());

        assertFalse(registry.names().isEmpty(),
                "一个模板都没扫到 —— 说明 target/classes/prompts/ 里的 .st 文件没了。"
                        + "这是 IntelliJ 和 Maven 同时写同一个输出目录造成的(不是代码问题),重跑一次 mvn test 即可。");
    }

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
        assertTrue(registry.names().contains("code-assistant-angle"), "应该加载到 code-assistant-angle.st");
        assertTrue(registry.names().contains("code-assistant-multi"), "应该加载到 code-assistant-multi.st");
        assertTrue(registry.names().contains("few-shot"), "应该加载到 few-shot.st");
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

        RenderedTemplate rendered = registry.render("code-assistant",
                Map.of("lang", "Java", "description", "编写一个冒泡排序"));

        assertEquals(1, rendered.sections().size());
        String text = rendered.sections().get(0).text();
        assertTrue(text.contains("资深 Java 开发工程师"), "占位符 {lang} 应该被替换");
        assertTrue(text.contains("编写一个冒泡排序"), "占位符 {description} 应该被替换");
        assertFalse(text.contains("{lang}"), "渲染后不该再有占位符");
        assertFalse(text.contains("{description}"), "渲染后不该再有占位符");
        assertFalse(text.contains("#!"), "指令行应该被剥掉");
    }

    @Test
    @DisplayName("别名参数能填上变量:传 message 也能填 {description}")
    void aliasFillsVariable() {
        PromptTemplateRegistry registry = registry(
                Map.of("code-assistant", Map.of("description", "message")));

        RenderedTemplate rendered = registry.render("code-assistant",
                Map.of("lang", "Java", "message", "编写一个冒泡排序"));

        assertTrue(rendered.sections().get(0).text().contains("编写一个冒泡排序"));
    }

    @Test
    @DisplayName("定界符:起止符相同的写法要在启动期被拒掉,并说明原因")
    void sameCharDelimitersRejected() {
        // StringTemplate 不支持 @@lang@@ 这种写法,起止符必须是两个不同的字符
        IllegalStateException ex = assertThrows(IllegalStateException.class,
                () -> PromptTemplateRegistry.resolveDelimiters("@@"));
        assertTrue(ex.getMessage().contains("不能是同一个字符"), "错误信息要说清真正的原因");

        char[] pair = PromptTemplateRegistry.resolveDelimiters("%$");
        assertEquals('%', pair[0]);
        assertEquals('$', pair[1]);
    }

    @Test
    @DisplayName("定界符:具名预设照常可用")
    void namedDelimiterPresets() {
        assertArrayEquals(new char[]{'{', '}'}, PromptTemplateRegistry.resolveDelimiters("curly"));
        assertArrayEquals(new char[]{'{', '}'}, PromptTemplateRegistry.resolveDelimiters("{}"));
        assertArrayEquals(new char[]{'<', '>'}, PromptTemplateRegistry.resolveDelimiters("angle"));
        assertArrayEquals(new char[]{'[', ']'}, PromptTemplateRegistry.resolveDelimiters("square"));
        assertArrayEquals(new char[]{'#', '{'}, PromptTemplateRegistry.resolveDelimiters("hash"));
    }

    @Test
    @DisplayName("启动期就要挡住「正文里有裸定界符」的模板,别等请求打进来才 500")
    void bareDelimiterFailsFast() {
        // 用尖括号定界符,正文里却写了 i < n —— StringTemplate 解析不了
        IllegalStateException ex = assertThrows(IllegalStateException.class,
                () -> PromptTemplateRegistry.buildSection("user",
                        "for (int i = 2; i < n; i++) { }", new char[]{'<', '>'}));

        assertTrue(ex.getMessage().contains("解析失败"), "错误信息要说清是模板正文解析不了");
        assertTrue(ex.getMessage().contains("裸的"), "错误信息要提示正文里出现了裸定界符");
        assertTrue(ex.getMessage().contains("转义"), "错误信息要告诉怎么改(加反斜杠转义)");
    }

    @Test
    @DisplayName("正文里的裸定界符被当成变量名时,错误提示要带上「裸定界符」的线索")
    void missingVariableCarriesDelimiterHint() {
        PromptTemplateRegistry registry = registry(Map.of());

        // code-assistant-angle 用的是尖括号定界符,少传变量时的提示要提醒「正文里可能有裸定界符」
        MissingVariableException ex = assertThrows(MissingVariableException.class,
                () -> registry.render("code-assistant-angle", Map.of("lang", "Java")));

        assertTrue(ex.getMessage().contains("缺少变量"), "要点名缺哪个变量");
        assertTrue(ex.getMessage().contains("裸的"), "要提醒正文里出现了裸定界符");
        assertTrue(ex.getMessage().contains("转义"), "要告诉怎么改(加反斜杠转义)");
    }

    @Test
    @DisplayName("公共别名(default)对所有模板生效")
    void wildcardAliasAppliesToEveryTemplate() {        PromptTemplateRegistry registry = registry(Map.of("default", Map.of("description", "message")));

        // code-assistant-multi 没有单独配别名,靠公共别名把 message 填进 {description}
        RenderedTemplate rendered = registry.render("code-assistant-multi",
                Map.of("lang", "Java", "message", "编写一个单例模式"));

        assertTrue(rendered.sections().get(1).text().contains("编写一个单例模式"));
    }

    @Test
    @DisplayName("同名参数优先于别名")
    void sameNameWinsOverAlias() {        PromptTemplateRegistry registry = registry(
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

    @Test
    @DisplayName("自定义占位符定界符:#!delimiters=<> 的模板用尖括号")
    void customDelimiters() {
        PromptTemplateRegistry registry = registry(Map.of());

        TemplateDefinition definition = registry.get("code-assistant-angle");
        assertEquals("<", String.valueOf(definition.delimiters()[0]));
        assertEquals(">", String.valueOf(definition.delimiters()[1]));
        assertEquals(List.of("lang", "description"), definition.variables());

        RenderedTemplate rendered = registry.render("code-assistant-angle",
                Map.of("lang", "Java", "description", "编写一个二分查找"));

        String text = rendered.sections().get(0).text();
        assertTrue(text.contains("资深 Java 开发工程师"));
        assertTrue(text.contains("编写一个二分查找"));
        assertFalse(text.contains("<lang>"), "尖括号占位符应该被替换掉");
    }

    @Test
    @DisplayName("多角色模板:#!role= 把一个文件拆成系统角色 + 用户角色")
    void multiRoleTemplate() {
        PromptTemplateRegistry registry = registry(Map.of());

        TemplateDefinition definition = registry.get("code-assistant-multi");
        assertEquals(List.of("system", "user"),
                definition.sections().stream().map(TemplateDefinition.Section::role).toList());
        assertFalse(definition.sections().get(0).content().contains("#!"));

        RenderedTemplate rendered = registry.render("code-assistant-multi",
                Map.of("lang", "Java", "description", "编写一个单例模式"));

        List<RenderedSection> sections = rendered.sections();
        assertEquals(2, sections.size());
        assertEquals("system", sections.get(0).role());
        assertTrue(sections.get(0).text().contains("资深 Java 开发工程师"));
        assertEquals("user", sections.get(1).role());
        assertTrue(sections.get(1).text().contains("编写一个单例模式"));

        // 消息类型要跟着角色走
        Message systemMessage = sections.get(0).message();
        Message userMessage = sections.get(1).message();
        assertEquals("system", systemMessage.getMessageType().getValue());
        assertEquals("user", userMessage.getMessageType().getValue());
    }

    @Test
    @DisplayName("few-shot 模板:system + user/assistant 交替,示例代码原样保留")
    void fewShotTemplateKeepsAssistantSection() {
        PromptTemplateRegistry registry = registry(Map.of());

        TemplateDefinition definition = registry.get("few-shot");
        assertEquals(List.of("system", "user", "assistant", "user"),
                definition.sections().stream().map(TemplateDefinition.Section::role).toList());

        RenderedTemplate rendered = registry.render("few-shot",
                Map.of("lang", "Java", "description", "编写一个快速排序"));

        List<RenderedSection> sections = rendered.sections();
        // 模板里的 Java 示例代码块不能被定界符吃掉
        assertTrue(sections.get(2).text().contains("public class Fibonacci"));
        assertTrue(sections.get(2).text().contains("public static int[] fibonacci(int n)"));
        assertTrue(sections.get(3).text().contains("编写一个快速排序"));
        assertEquals("assistant", sections.get(2).message().getMessageType().getValue());
    }
}
