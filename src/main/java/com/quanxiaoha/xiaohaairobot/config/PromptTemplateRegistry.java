package com.quanxiaoha.xiaohaairobot.config;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.ai.chat.prompt.PromptTemplate;
import org.springframework.core.io.Resource;
import org.springframework.core.io.support.PathMatchingResourcePatternResolver;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 提示词模板仓库 —— 启动时把 {@code classpath:prompts/*.st} 全量读进来。
 *
 * <p><b>为什么要从文件读</b>:提示词模板是「固定部分(角色 + 任务 + 格式要求)」+「占位符(变量)」。
 * 固定部分是要反复打磨的,写死在 Java 里改一次要重新编译发布;
 * 放进 {@code .st} 文件,改完重启就生效,业务代码一行都不用动。
 *
 * <p><b>模板文件长什么样</b>({@code prompts/code-assistant.st}):
 * <pre>
 * 你是一位资深 {lang} 开发工程师。请严格遵循以下要求编写代码：
 * 1. 功能描述：{description}
 * 2. 代码需包含详细注释
 * 3. 使用业界最佳实践
 * </pre>
 * {@code {lang}} / {@code {description}} 就是占位符,调用时用 Map 填进去。
 *
 * <p><b>加一个新模板 = 放一个文件</b>:往 {@code src/main/resources/prompts/} 里丢一个
 * {@code xxx.st},重启就多一个模板,Java 不用动。
 *
 * <p>⚠️ <b>模板正文里不能出现裸的 {@code {}</b>(StringTemplate 语法):
 * <ul>
 *   <li>写 {@code {description}} 是「变量」;写 {@code {}} 会被 ST 当成表达式解析 → 渲染直接报错</li>
 *   <li>需要输出字面量花括号时,写成 {@code \{} 和 \}}</li>
 *   <li>所以模板里别贴 Java 代码块({@code if (x) { ... }})—— 要贴就先把花括号转义</li>
 * </ul>
 */
@Component
public class PromptTemplateRegistry {

    private static final Logger log = LoggerFactory.getLogger(PromptTemplateRegistry.class);

    /** 模板文件所在位置(classpath) */
    private static final String LOCATION = "classpath*:prompts/*";

    /** 占位符的正则:只认 {@code {标识符}} 这种最朴素的写法 */
    private static final Pattern VARIABLE = Pattern.compile("(?<!\\\\)\\{([a-zA-Z_][a-zA-Z0-9_]*)\\}");

    /** 模板名 → 模板定义(LinkedHashMap 保留扫描顺序,接口返回的列表顺序稳定) */
    private final Map<String, TemplateDefinition> templates = new LinkedHashMap<>();

    /** 变量别名配置(app.prompt-templates.aliases.*) */
    private final PromptTemplateProperties properties;

    public PromptTemplateRegistry(PromptTemplateProperties properties) {
        this.properties = properties;
        load();
    }

    /** 启动期把 classpath:prompts/ 下的模板全读进来 */
    private void load() {
        Resource[] resources;
        try {
            resources = new PathMatchingResourcePatternResolver().getResources(LOCATION);
        } catch (IOException e) {
            throw new IllegalStateException("扫描提示词模板目录失败: " + LOCATION, e);
        }
        for (Resource resource : resources) {
            String filename = resource.getFilename();
            if (filename == null) {
                continue;
            }
            // 只认 .st / .txt 两种纯文本模板
            if (!filename.endsWith(".st") && !filename.endsWith(".txt")) {
                continue;
            }
            String name = filename.substring(0, filename.lastIndexOf('.'));
            try {
                String content = readUtf8(resource);
                templates.put(name, new TemplateDefinition(name, content));
            } catch (IOException e) {
                // 一个模板读不出来不该让整个服务起不来,记日志跳过即可
                log.warn("[prompt-template] 读取模板失败,已跳过 name={} file={}", name, filename, e);
            }
        }
        log.info("[prompt-template] 启动期共加载 {} 个提示词模板: {}", templates.size(), templates.keySet());
    }

    /**
     * 读模板文件 —— <b>显式按 UTF-8 解码</b>。
     *
     * <p>⚠️ Spring AI 的 {@code new PromptTemplate(Resource)} 用的是
     * {@code Charset.defaultCharset()}:在中文 Windows 上是 GBK,
     * 模板里的中文会变成乱码。虽然 JDK 18+ 默认就是 UTF-8,
     * 但依赖平台默认值迟早会在某台机器上翻车 —— 自己按 UTF-8 读最稳。
     */
    private static String readUtf8(Resource resource) throws IOException {
        try (var in = resource.getInputStream()) {
            return new String(in.readAllBytes(), StandardCharsets.UTF_8);
        }
    }

    /** 全部模板名 */
    public List<String> names() {
        return List.copyOf(templates.keySet());
    }

    /** 取模板定义;不存在抛 {@link TemplateNotFoundException} */
    public TemplateDefinition get(String name) {
        TemplateDefinition definition = templates.get(name);
        if (definition == null) {
            throw new TemplateNotFoundException(name, names());
        }
        return definition;
    }

    /**
     * 渲染模板:把变量填进占位符,得到最终要发给模型的提示词文本。
     *
     * <p><b>先校验再渲染</b>:Spring AI 的 ST 渲染器在缺变量时会抛
     * {@code IllegalStateException("Not all variables were replaced in the template...")},
     * 那句英文对调用方不友好。这里提前算出缺哪些变量,给出中文提示。
     *
     * <p><b>变量别名</b>:模板里叫 {@code description} 的变量,
     * 如果 yml 里配了 {@code aliases.code-assistant.description: message},
     * 那么调用方传 {@code ?message=xxx} 也能填上它(同名参数优先)。
     *
     * @param name      模板名
     * @param variables 变量表
     * @return 渲染后的文本
     * @throws TemplateNotFoundException  模板不存在
     * @throws MissingVariableException   少了必填变量
     */
    public String render(String name, Map<String, Object> variables) {
        TemplateDefinition definition = get(name);
        Map<String, Object> resolved = resolveVariables(name, definition, variables);

        List<String> missing = new ArrayList<>();
        for (String variable : definition.variables()) {
            if (!resolved.containsKey(variable)) {
                missing.add(variable);
            }
        }
        if (!missing.isEmpty()) {
            throw new MissingVariableException(name, missing);
        }

        // PromptTemplate 是不可变的(render 每次新建 ST 解析),多个请求共用一个实例没问题
        return definition.promptTemplate().render(resolved);
    }

    /**
     * 把「调用方传的参数」归一化成「模板要的变量」——补上别名的值。
     *
     * <p>同名参数优先:调用方同时传了 {@code description} 和 {@code message} 时,以 {@code description} 为准。
     *
     * @param name      模板名
     * @param variables 调用方传的参数
     * @return 归一化后的变量表(模板里每个变量都有值)
     * @throws TemplateNotFoundException 模板不存在
     */
    public Map<String, Object> resolve(String name, Map<String, Object> variables) {
        return resolveVariables(name, get(name), variables);
    }

    private Map<String, Object> resolveVariables(String name, TemplateDefinition definition,
                                                 Map<String, Object> variables) {
        Map<String, Object> resolved = new LinkedHashMap<>(variables);
        Map<String, String> aliases = properties.aliasesOf(name);
        for (Map.Entry<String, String> entry : aliases.entrySet()) {
            String variable = entry.getKey();   // 模板里的变量名
            String alias = entry.getValue();    // 别名(调用方实际传的参数名)
            if (resolved.containsKey(variable)) {
                continue;                       // 同名参数已经给了,别名不用
            }
            if (variables.containsKey(alias)) {
                resolved.put(variable, variables.get(alias));
            }
        }
        return resolved;
    }

    /**
     * 一个提示词模板。
     *
     * @param name          模板名(文件名去掉扩展名)
     * @param promptTemplate Spring AI 的模板对象(启动期创建一次,复用)
     * @param variables     模板里用到的占位符名
     */
    public record TemplateDefinition(String name, PromptTemplate promptTemplate, List<String> variables) {

        TemplateDefinition(String name, String content) {
            this(name, new PromptTemplate(content), extractVariables(content));
        }

        /** 模板原文(用于接口预览) */
        public String content() {
            return promptTemplate.getTemplate();
        }

        /**
         * 从模板正文里扫出占位符名。
         *
         * <p>用正则而不是 ST 解析器:ST 内部的变量扫描是私有的,拿不到;
         * 而业务模板用的就是 {@code {name}} 这种最朴素的写法,正则足够,
         * 而且顺带排除了 ST 的列表表达式({@code {items; separator=", "}})和转义写法({@code \{}})。
         */
        private static List<String> extractVariables(String content) {
            List<String> found = new ArrayList<>();
            Matcher matcher = VARIABLE.matcher(content);
            while (matcher.find()) {
                String variable = matcher.group(1);
                if (!found.contains(variable)) {
                    found.add(variable);
                }
            }
            return List.copyOf(found);
        }
    }

    /** 模板不存在 */
    public static class TemplateNotFoundException extends RuntimeException {
        public TemplateNotFoundException(String name, List<String> available) {
            super("提示词模板 '" + name + "' 不存在。可用模板: " + String.join("、", available));
        }
    }

    /** 模板缺少必填变量 */
    public static class MissingVariableException extends RuntimeException {
        public MissingVariableException(String name, List<String> missing) {
            super("提示词模板 '" + name + "' 缺少变量: " + String.join("、", missing));
        }
    }
}
