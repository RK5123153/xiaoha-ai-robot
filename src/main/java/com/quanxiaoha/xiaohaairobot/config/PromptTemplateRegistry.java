package com.quanxiaoha.xiaohaairobot.config;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.messages.Message;
import org.springframework.ai.chat.messages.SystemMessage;
import org.springframework.ai.chat.messages.UserMessage;
import org.springframework.ai.chat.prompt.PromptTemplate;
import org.springframework.ai.chat.prompt.SystemPromptTemplate;
import org.springframework.ai.template.TemplateRenderer;
import org.springframework.ai.template.st.StTemplateRenderer;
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
 * <p><b>指令行(以 {@code #!} 开头,渲染前会被剥掉)</b>:
 * <pre>
 * #!delimiters=&lt;&gt;      ← 自定义占位符定界符(默认 {});可选 curly / angle / square / hash
 * #!role=system            ← 从这里开始的内容是「系统角色」那一段
 * #!role=user              ← 从这里开始的内容是「用户角色」那一段
 * </pre>
 * <ul>
 *   <li>没有 {@code #!role=} 指令 → 整个文件就是一段,角色默认 <b>user</b>(用户角色)</li>
 *   <li>有多个 {@code #!role=} → 一个文件承载<b>多个角色</b>:
 *       系统角色段 + 用户角色段(也可以再来几段 user/assistant 组成 few-shot 示例)</li>
 *   <li>没有 {@code #!delimiters=} → 用默认的 {@code {}}</li>
 * </ul>
 *
 * <p>⚠️ <b>定界符换了,模板里就不能出现裸的定界符</b>:
 * <ul>
 *   <li>默认 {@code {}}:模板正文里不能有裸的 {@code {}(比如 Java 代码块 {@code if (x) { ... }}),
 *       要字面量花括号就写成 {@code \{} 和 \}}</li>
 *   <li>换成 {@code <>}:反过来不能有裸的 {@code < >}(比如泛型 {@code List<String>}、HTML 标签)——
 *       这正是「模板正文里要贴代码」时改用尖括号定界符的原因</li>
 *   <li>要输出字面量的定界符,在它前面加一个反斜杠就行:{@code \<= 0} 会渲染成 {@code <= 0}</li>
 * </ul>
 *
 * <p>⚠️ <b>ST 不支持「起始符 == 结束符」</b>:所以 {@code @@lang@@}、{@code $$lang$$} 这种写法
 * 会直接报「template string is not valid」—— 两个定界符必须是<b>不同的</b>字符。
 */
@Component
public class PromptTemplateRegistry {

    private static final Logger log = LoggerFactory.getLogger(PromptTemplateRegistry.class);

    /** 模板文件所在位置(classpath) */
    private static final String LOCATION = "classpath*:prompts/*";

    /** 指令行前缀 */
    private static final String DIRECTIVE = "#!";

    /** 默认角色:没有 #!role= 指令时的角色 */
    private static final String DEFAULT_ROLE = "user";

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
                templates.put(name, parse(name, content));
            } catch (IOException e) {
                // 一个模板读不出来不该让整个服务起不来,记日志跳过即可
                log.warn("[prompt-template] 读取模板失败,已跳过 name={} file={}", name, filename, e);
            } catch (RuntimeException e) {
                // 模板写错了(未知指令、未知定界符)要立刻暴露出来,不能带着半残的模板上线
                throw new IllegalStateException("提示词模板 '" + name + "' 解析失败: " + e.getMessage(), e);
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

    // ────────────────────────── 模板解析 ──────────────────────────

    /**
     * 解析一个模板文件:剥掉指令行、切分角色段、建好各自的 PromptTemplate。
     *
     * @param name    模板名
     * @param content 文件全文
     */
    private static TemplateDefinition parse(String name, String content) {
        String[] lines = content.split("\n", -1);

        // ── 第一遍:先把「定界符」指令找出来 ──
        // 它对整个文件生效,所以必须先于分段解析拿到手 ——
        // 否则写在中间的 #!delimiters= 只会对它后面的段落生效。
        char[] delimiters = null;
        for (String line : lines) {
            String trimmed = line.trim();
            if (!trimmed.startsWith(DIRECTIVE)) {
                continue;
            }
            String[] parts = splitDirective(trimmed);
            if ("delimiters".equals(parts[0])) {
                delimiters = resolveDelimiters(parts[1]);
            } else if (!"role".equals(parts[0])) {
                throw new IllegalStateException("未知的模板指令 '" + DIRECTIVE + parts[0]
                        + "',支持的指令: " + DIRECTIVE + "delimiters / " + DIRECTIVE + "role");
            }
        }

        // ── 第二遍:按角色分段 ──
        List<TemplateDefinition.Section> sections = new ArrayList<>();

        // 没声明定界符 → 用默认的 {}。这里定死成「永远有值」,
        // 后面拼错误提示、给接口返回时就不用到处判空。
        char[] effectiveDelimiters = (delimiters == null) ? new char[]{'{', '}'} : delimiters;

        String currentRole = DEFAULT_ROLE;
        StringBuilder current = new StringBuilder();
        boolean sectionStarted = false;

        for (String line : lines) {
            String trimmed = line.trim();
            if (trimmed.startsWith(DIRECTIVE)) {
                String[] parts = splitDirective(trimmed);
                if ("role".equals(parts[0])) {
                    // 上一段结束,开新的一段
                    if (sectionStarted) {
                        sections.add(buildSection(currentRole, current.toString(), effectiveDelimiters));
                    }
                    current.setLength(0);
                    sectionStarted = false;
                    currentRole = parts[1].toLowerCase();
                }
                continue; // 指令行本身不进正文
            }
            current.append(line).append('\n');
            sectionStarted = true;
        }
        if (sectionStarted) {
            sections.add(buildSection(currentRole, current.toString(), effectiveDelimiters));
        }
        if (sections.isEmpty()) {
            throw new IllegalStateException("模板内容为空");
        }

        // 变量清单 = 各段变量的并集
        List<String> variables = new ArrayList<>();
        for (TemplateDefinition.Section section : sections) {
            for (String variable : section.variables()) {
                if (!variables.contains(variable)) {
                    variables.add(variable);
                }
            }
        }
        return new TemplateDefinition(name, effectiveDelimiters, sections, List.copyOf(variables));
    }

    /** 拆指令行:{@code #!key=value} → {@code [key, value]} */
    private static String[] splitDirective(String trimmedLine) {
        String directive = trimmedLine.substring(DIRECTIVE.length()).trim();
        int eq = directive.indexOf('=');
        if (eq < 0) {
            return new String[]{directive.toLowerCase(), ""};
        }
        return new String[]{
                directive.substring(0, eq).trim().toLowerCase(),
                directive.substring(eq + 1).trim()};
    }

    /**
     * 把定界符写法翻译成「起始符 + 结束符」两个字符。
     *
     * <p>支持具名预设,以及任意两个<b>不同</b>的字符:
     * <ul>
     *   <li>{@code curly} / {@code {}} → <code>{ }</code></li>
     *   <li>{@code angle} / {@code <>} → <code>&lt; &gt;</code></li>
     *   <li>{@code square} / {@code []} → <code>[ ]</code></li>
     *   <li>{@code hash} / {@code #{}} → <code># {</code></li>
     *   <li>{@code %%} → <code>% %</code>(任意两个不同字符都行)</li>
     * </ul>
     *
     * <p>⚠️ <b>起始符和结束符不能是同一个字符</b>:StringTemplate 不支持
     * {@code @@lang@@} 这种写法,会直接抛「template string is not valid」。
     * 所以 {@code @@} / {@code $$} 这类写法在这里直接拒掉,并说明原因。
     */
    static char[] resolveDelimiters(String spec) {
        return switch (spec) {
            case "curly", "{}" -> new char[]{'{', '}'};
            case "angle", "<>" -> new char[]{'<', '>'};
            case "square", "[]" -> new char[]{'[', ']'};
            case "hash", "#{}" -> new char[]{'#', '{'};
            default -> {
                if (spec.length() == 2) {
                    char start = spec.charAt(0);
                    char end = spec.charAt(1);
                    if (start == end) {
                        throw new IllegalStateException("占位符定界符 '" + spec
                                + "' 无效:起始符和结束符不能是同一个字符 —— "
                                + "StringTemplate 不支持 " + spec + "lang" + spec + " 这种写法,"
                                + "请换成两个不同的字符(如 " + spec.charAt(0) + "x" + spec.charAt(0) + ")");
                    }
                    yield new char[]{start, end};
                }
                throw new IllegalStateException("未知的占位符定界符 '" + spec
                        + "',可选: curly / angle / square / hash,或直接写两个不同的字符(如 <>)");
            }
        };
    }

    /** 建一段:内容 + 该段的 PromptTemplate + 该段用到的变量 */
    static TemplateDefinition.Section buildSection(String role, String content, char[] delimiters) {
        char[] delims = (delimiters == null) ? new char[]{'{', '}'} : delimiters;
        TemplateRenderer renderer = StTemplateRenderer.builder()
                .startDelimiterToken(delims[0])
                .endDelimiterToken(delims[1])
                .build();

        PromptTemplate promptTemplate = buildPromptTemplate(role, content, renderer);
        // 启动期就验一遍语法:模板写坏了要立刻炸,而不是等请求打进来才 500
        validateSyntax(role, content, delims, promptTemplate);
        return new TemplateDefinition.Section(role, content, promptTemplate, extractVariables(content, delims));
    }

    /**
     * <b>启动期</b>校验一段模板的语法能不能被渲染器解析。
     *
     * <p>做法:用空变量表渲染一次。
     * <ul>
     *   <li>抛 {@code IllegalStateException}(缺变量)→ 语法没问题,模板本来就是给调用方填的,放过</li>
     *   <li>抛 {@code IllegalArgumentException}(解析不了)→ <b>正文里有裸的定界符</b>,
     *       比如用 {@code <>} 定界符时正文里写了 {@code i < n}、{@code List<String>}。
     *       直接让服务起不来,并说清楚怎么改 —— 比等线上请求打进来报 500 强得多</li>
     * </ul>
     *
     * @param role      角色(只为了报错时好定位)
     * @param content   段落原文
     * @param delimiters 定界符
     * @param template  该段的 PromptTemplate
     */
    static void validateSyntax(String role, String content, char[] delimiters, PromptTemplate template) {
        try {
            template.render(Map.of());
        } catch (IllegalStateException e) {
            // 缺变量 —— 正常情况(变量本来就是调用方填的),语法是好的
            return;
        } catch (IllegalArgumentException e) {
            throw new IllegalStateException(String.format(
                    "模板正文解析失败(role=%s):%s。该模板的占位符定界符是 '%c%c',"
                            + "正文里不能出现裸的 '%c' / '%c'(比如 Java 代码里的 i < n、List<String>);"
                            + "要输出字面量的定界符,在它前面加一个反斜杠转义即可",
                    role, e.getMessage(), delimiters[0], delimiters[1], delimiters[0], delimiters[1]), e);
        }
    }

    /**
     * 按角色建 PromptTemplate。
     *
     * <p><b>系统角色用 {@link SystemPromptTemplate}</b> —— 它的 {@code createMessage()} 出来的是
     * {@code SystemMessage},而不是 {@code UserMessage}。
     *
     * <p>⚠️ <b>不能写成链式调用</b>:
     * {@code SystemPromptTemplate.builder().renderer(r).template(c).build()}
     * 拿到的是<b>普通 PromptTemplate</b> —— 因为父类的 {@code renderer()} 返回父类 Builder,
     * 静态类型一断,后面调到的就是父类的 {@code build()}。必须分步写。
     */
    private static PromptTemplate buildPromptTemplate(String role, String content, TemplateRenderer renderer) {
        if ("system".equals(role)) {
            SystemPromptTemplate.Builder builder = SystemPromptTemplate.builder();
            builder.renderer(renderer);
            builder.template(content);
            return builder.build();
        }
        return PromptTemplate.builder().template(content).renderer(renderer).build();
    }

    /**
     * 从一段内容里扫出占位符名。
     *
     * <p>用正则而不是 ST 解析器:ST 内部的变量扫描是私有的,拿不到;
     * 而业务模板用的就是 {@code {name}} 这种最朴素的写法,正则足够,
     * 而且顺带排除了 ST 的列表表达式({@code {items; separator=", "}})和转义写法({@code \{}})。
     *
     * @param content   段落内容
     * @param delimiters 定界符(起始符 + 结束符)
     */
    private static List<String> extractVariables(String content, char[] delimiters) {
        Pattern pattern = Pattern.compile("(?<!\\\\)"
                + Pattern.quote(String.valueOf(delimiters[0]))
                + "([a-zA-Z_][a-zA-Z0-9_]*)"
                + Pattern.quote(String.valueOf(delimiters[1])));

        List<String> found = new ArrayList<>();
        Matcher matcher = pattern.matcher(content);
        while (matcher.find()) {
            String variable = matcher.group(1);
            if (!found.contains(variable)) {
                found.add(variable);
            }
        }
        return List.copyOf(found);
    }

    // ────────────────────────── 对外 API ──────────────────────────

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
     * 渲染模板:把变量填进占位符,得到最终要发给模型的消息。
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
     * @return 渲染结果(每段一个角色 + 文本 + 对应的 Message)
     * @throws TemplateNotFoundException  模板不存在
     * @throws MissingVariableException   少了必填变量
     */
    public RenderedTemplate render(String name, Map<String, Object> variables) {
        TemplateDefinition definition = get(name);
        Map<String, Object> resolved = resolveVariables(name, definition, variables);

        List<String> missing = new ArrayList<>();
        for (String variable : definition.variables()) {
            if (!resolved.containsKey(variable)) {
                missing.add(variable);
            }
        }
        if (!missing.isEmpty()) {
            throw new MissingVariableException(name, missing, definition.delimiterHint());
        }

        List<RenderedSection> rendered = new ArrayList<>(definition.sections().size());
        for (TemplateDefinition.Section section : definition.sections()) {
            String text;
            try {
                text = section.promptTemplate().render(resolved);
            } catch (IllegalArgumentException e) {
                // 启动期已经验过一遍语法,这里还能炸,只可能是模板在运行期被改过(热替换之类)。
                // 照样翻译成能看懂的错,别把 ST 的英文异常甩给前端。
                throw new TemplateRenderException(name, definition.delimiterHint(), e);
            }
            rendered.add(new RenderedSection(section.role(), text, toMessage(section.role(), text)));
        }
        return new RenderedTemplate(name, List.copyOf(rendered), definition.variables());
    }

    /** 角色 → 对应的 Message 类型 */
    private static Message toMessage(String role, String text) {
        return switch (role) {
            case "system" -> new SystemMessage(text);
            case "assistant" -> new AssistantMessage(text);
            default -> new UserMessage(text);
        };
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

    // ────────────────────────── 数据结构 ──────────────────────────

    /**
     * 一个提示词模板。
     *
     * @param name       模板名(文件名去掉扩展名)
     * @param delimiters 占位符定界符(起始符 + 结束符),null 表示默认的 {@code {}}
     * @param sections   角色分段(一个文件可以有多段)
     * @param variables  整个模板用到的变量(各段并集)
     */
    public record TemplateDefinition(String name, char[] delimiters,
                                     List<Section> sections, List<String> variables) {

        /**
         * 模板的一段(一个角色)。
         *
         * @param role           角色:system / user / assistant
         * @param content        段落原文
         * @param promptTemplate 该段的 PromptTemplate(渲染器已按定界符配好)
         * @param variables      该段用到的变量
         */
        public record Section(String role, String content, PromptTemplate promptTemplate,
                              List<String> variables) {
        }

        /** 定界符的人话描述,用于错误提示 */
        public String delimiterHint() {
            return "该模板的占位符定界符是 '"
                    + delimiters[0] + delimiters[1]
                    + "',模板正文里不能出现裸的 '"
                    + delimiters[0] + "' / '" + delimiters[1]
                    + "'(要字面量写法请加反斜杠转义);"
                    + "缺这个变量多半是正文里出现了裸定界符,被当成了变量名";
        }
    }

    /**
     * 渲染结果。
     *
     * @param name      模板名
     * @param sections  各段的渲染结果
     * @param variables 模板需要的变量清单
     */
    public record RenderedTemplate(String name, List<RenderedSection> sections, List<String> variables) {
    }

    /**
     * 一段的渲染结果。
     *
     * @param role    角色
     * @param text    渲染后的文本
     * @param message 对应的消息对象(可直接塞进 Prompt)
     */
    public record RenderedSection(String role, String text, Message message) {
    }

    /** 模板不存在 */
    public static class TemplateNotFoundException extends RuntimeException {
        public TemplateNotFoundException(String name, List<String> available) {
            super("提示词模板 '" + name + "' 不存在。可用模板: " + String.join("、", available));
        }
    }

    /** 模板缺少必填变量 */
    public static class MissingVariableException extends RuntimeException {
        public MissingVariableException(String name, List<String> missing, String hint) {
            super("提示词模板 '" + name + "' 缺少变量: " + String.join("、", missing)
                    + (hint == null || hint.isEmpty() ? "" : "。" + hint));
        }
    }

    /** 模板正文渲染不了(多半是出现了裸定界符) */
    public static class TemplateRenderException extends RuntimeException {
        public TemplateRenderException(String name, String hint, Throwable cause) {
            super("提示词模板 '" + name + "' 渲染失败。" + hint, cause);
        }
    }
}
