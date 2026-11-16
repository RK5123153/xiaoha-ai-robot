package com.quanxiaoha.xiaohaairobot.controller;

import com.quanxiaoha.xiaohaairobot.config.ChatClientConfig;
import com.quanxiaoha.xiaohaairobot.config.SseProperties;
import com.quanxiaoha.xiaohaairobot.config.ChatModelRouter;
import com.quanxiaoha.xiaohaairobot.config.ChatModelRouter.Resolved;
import com.quanxiaoha.xiaohaairobot.config.PromptTemplateProperties;
import com.quanxiaoha.xiaohaairobot.config.PromptTemplateRegistry;
import com.quanxiaoha.xiaohaairobot.config.PromptTemplateRegistry.MissingVariableException;
import com.quanxiaoha.xiaohaairobot.config.PromptTemplateRegistry.RenderedSection;
import com.quanxiaoha.xiaohaairobot.config.PromptTemplateRegistry.RenderedTemplate;
import com.quanxiaoha.xiaohaairobot.config.PromptTemplateRegistry.TemplateDefinition;
import com.quanxiaoha.xiaohaairobot.config.PromptTemplateRegistry.TemplateNotFoundException;
import com.quanxiaoha.xiaohaairobot.config.PromptTemplateRegistry.TemplateRenderException;
import com.quanxiaoha.xiaohaairobot.support.ChatContentSupport;
import com.quanxiaoha.xiaohaairobot.support.PromptSupport;
import com.quanxiaoha.xiaohaairobot.support.SseChatSupport;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.annotation.Resource;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.ai.chat.messages.Message;
import org.springframework.ai.chat.messages.SystemMessage;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.prompt.Prompt;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * 提示词模板 —— 「给 AI 的填空题」。
 *
 * <p><b>什么是提示词模板</b>:固定部分(角色定义、核心任务、输出格式要求、风格语气、
 * 背景信息)+ 可替换的占位符({@code {lang}}、{@code {description}})。
 * 用户只填关键信息,就能稳定拿到符合预期的输出 —— 不用每次从头写一大段提示词。
 *
 * <p><b>本项目怎么落地</b>:
 * <ul>
 *   <li>模板放在 {@code src/main/resources/prompts/*.st},{@link PromptTemplateRegistry}
 *       启动时全量读进内存。<b>加模板 = 放文件</b>,Java 不用动</li>
 *   <li>占位符用 {@code {名字}} 的形式,调用时用 Map 填进去</li>
 *   <li>渲染用 Spring AI 的 {@code PromptTemplate}(底层是 StringTemplate)</li>
 * </ul>
 *
 * <p><b>模板文件支持两个指令行</b>(以 {@code #!} 开头,渲染前会被剥掉):
 * <pre>
 * #!delimiters=&lt;&gt;     ← 自定义占位符定界符(默认 {});可选 curly / angle / square / hash
 * #!role=system           ← 从这里开始是「系统角色」段
 * #!role=user             ← 从这里开始是「用户角色」段
 * </pre>
 * 一个文件可以承载<b>多个角色</b>(系统角色 + 用户角色,甚至 user/assistant 交替的 few-shot 示例)。
 * 没有 {@code #!role=} 指令时,整个文件就是一段用户角色模板。
 *
 * <p><b>接口</b>:
 * <ul>
 *   <li>{@code GET /v7/ai/generateStream} —— 流式对话。
 *       <b>除保留参数外的所有 query 参数都会当作模板变量</b>,
 *       所以教程里的写法原样可用:
 *       {@code ?template=code-assistant&message=编写一个冒泡排序&lang=Java}</li>
 *   <li>{@code POST /v7/ai/generate} —— 同步版,变量放 JSON body(适合多行文本)</li>
 *   <li>{@code GET /v7/ai/template} —— 只渲染、不调模型,预览最终提示词</li>
 *   <li>{@code GET /v7/ai/templates} —— 模板清单(名字 / 定界符 / 角色 / 占位符)</li>
 * </ul>
 *
 * <p><b>保留参数</b>(不会当成模板变量):{@code template}(选哪个模板)、{@code model}(选模型)、
 * {@code system}(换系统角色)。
 *
 * <p><b>提示词长什么样</b>:
 * <ul>
 *   <li><b>系统角色</b> = 「身份」+ 本项目统一的输出格式规则。
 *       身份来自:① {@code ?system=} 参数 ② 模板里的 {@code #!role=system} 段 ③ 默认身份(依次优先)</li>
 *   <li><b>其它角色段</b>(user / assistant)按模板里的顺序原样带上</li>
 * </ul>
 *
 * <p>调用示例:
 * <ul>
 *   <li>http://localhost:8080/v7/ai/generateStream?message=编写一个冒泡排序&amp;lang=Java</li>
 *   <li>http://localhost:8080/v7/ai/generateStream?template=code-assistant-angle&amp;message=...&amp;lang=Java(尖括号占位符)</li>
 *   <li>http://localhost:8080/v7/ai/generateStream?template=code-assistant-multi&amp;message=...&amp;lang=Java(多角色)</li>
 *   <li>http://localhost:8080/v7/ai/generateStream?template=translator&amp;sourceLang=中文&amp;targetLang=英文&amp;text=你好</li>
 *   <li>http://localhost:8080/v7/ai/templates</li>
 * </ul>
 */
@RestController
@RequestMapping("/v7/ai")
@Tag(name = "对话 · 提示词模板", description = "/v7/ai/** —— 从 .st 文件加载提示词模板,支持自定义占位符与多角色")
public class PromptTemplateController {

    /** SSE 超时配置(app.sse.timeout-ms) */
    @Resource
    private SseProperties sseProps;

    private static final Logger log = LoggerFactory.getLogger(PromptTemplateController.class);

    /**
     * 保留参数 —— 这些是「接口自己的参数」,不能当成模板变量。
     *
     * <p>比如 {@code ?template=code-assistant&message=xxx&lang=Java} 里,
     * {@code template} 是选模板的,真正填进占位符的只有 {@code message} 和 {@code lang}。
     */
    private static final Set<String> RESERVED_PARAMS = Set.of("template", "model", "system");

    /** 默认模板:不传 template 时用它 */
    private static final String DEFAULT_TEMPLATE = "code-assistant";

    /** 提示词模板仓库(启动时从 classpath:prompts/ 读进来) */
    @Resource
    private PromptTemplateRegistry registry;

    /** 模型路由:把 {@code ?model=} 解析成 (provider, 模型 ID) */
    @Resource
    private ChatModelRouter router;


    /**
     * 模板化对话(流式)。
     *
     * <p>调用示例:
     * <pre>
     *   GET /v7/ai/generateStream?message=编写一个冒泡排序&amp;lang=Java
     *   GET /v7/ai/generateStream?template=code-assistant-angle&amp;message=...&amp;lang=Java
     * </pre>
     *
     * <p>除保留参数外的所有 query 参数都会当作模板变量,所以换模板只要改 {@code template},
     * 变量名跟着模板走(比如 translator 模板要的是 sourceLang / targetLang / text)。
     *
     * @param template 模板名(默认 code-assistant)
     * @param model    模型标识,与其他路径同一套路由规则
     * @param system   系统角色(可选):临时替换身份;不传则用模板自带的系统角色段,再没有就用默认身份
     * @param params   其余 query 参数 = 模板变量
     */
    @GetMapping(value = "/generateStream", produces = MediaType.TEXT_EVENT_STREAM_VALUE)
    public SseEmitter generateStream(
            @RequestParam(value = "template", defaultValue = DEFAULT_TEMPLATE) String template,
            @RequestParam(value = "model", defaultValue = "") String model,
            @RequestParam(value = "system", defaultValue = "") String system,
            @RequestParam Map<String, String> params) {
        Map<String, Object> variables = variablesOf(params);
        RenderedTemplate rendered = render(template, variables);

        Resolved r = router.resolve(model);
        log.info("[v7-stream] template={} provider={} model={} variables={}",
                template, r.provider(), r.model(), variables.keySet());
        ChatModel chatModel = router.chatModelOf(r);

        // 整条流的总时限(app.sse.timeout-ms,默认 5 分钟)
        return SseChatSupport.stream(chatModel, buildPrompt(rendered, system), sseProps.getTimeoutMs(),
                answer -> {
                    // 本路径无状态,不需要写回记忆
                },
                reason -> log.warn("[v7-stream] 没有正文输出,template={} finishReason={} → {}",
                        template, reason, ChatContentSupport.emptyAnswerTip(reason)));
    }

    /**
     * 从请求体里取模板变量。
     *
     * <p>⚠️ 以前是直接强转 {@code (Map<String, Object>) body.getOrDefault("variables", Map.of())}:
     * <ul>
     *   <li>{@code "variables": null} → getOrDefault 返回 null → 后面 NPE</li>
     *   <li>{@code "variables": ["a","b"]}(传成了数组)→ ClassCastException → 500</li>
     * </ul>
     * 现在类型不对就当没传,并给出明确提示。
     */
    @SuppressWarnings("unchecked")
    private static Map<String, Object> variablesFromBody(Map<String, Object> body) {
        Object raw = body.get("variables");
        if (raw == null) {
            return Map.of();
        }
        if (raw instanceof Map<?, ?> map) {
            return (Map<String, Object>) map;
        }
        throw new ResponseStatusException(HttpStatus.BAD_REQUEST,
                "variables 必须是一个对象(键值对),现在收到的是 " + raw.getClass().getSimpleName());
    }

    /**
     * 同步版 —— 变量放 JSON body,适合多行文本 / 带引号的内容。
     *
     * <p>请求体:
     * <pre>
     * {
     *   "template": "code-assistant",
     *   "variables": { "message": "编写一个冒泡排序", "lang": "Java" },
     *   "model": "m3",
     *   "system": "请扮演一名资深 Java 导师"
     * }
     * </pre>
     */
    @PostMapping("/generate")
    public String generate(@RequestBody Map<String, Object> body) {
        String template = String.valueOf(body.getOrDefault("template", DEFAULT_TEMPLATE));
        Map<String, Object> variables = variablesFromBody(body);
        String model = String.valueOf(body.getOrDefault("model", ""));
        String system = String.valueOf(body.getOrDefault("system", ""));

        RenderedTemplate rendered = render(template, variables);

        Resolved r = router.resolve(model);
        log.info("[v7-sync] template={} provider={} model={} variables={}",
                template, r.provider(), r.model(), variables.keySet());
        ChatModel chatModel = router.chatModelOf(r);

        ChatResponse response = chatModel.call(buildPrompt(rendered, system));
        // ⚠️ 取正文要取最后一个 Generation(见 ChatContentSupport),getResult() 拿到的是思考草稿
        String answer = ChatContentSupport.requireAnswer(response);
        return answer;
    }

    /**
     * 只渲染、不调模型 —— 预览这次会发给模型的完整提示词。
     *
     * <p>返回:模板原文(按角色分段)、渲染后的每段文本、以及最终 Prompt 的消息结构
     * (和 {@code /v3/ai/prompt} 一个口径)。
     */
    @GetMapping("/template")
    public Map<String, Object> template(
            @RequestParam(value = "template", defaultValue = DEFAULT_TEMPLATE) String name,
            @RequestParam(value = "system", defaultValue = "") String system,
            @RequestParam Map<String, String> params) {
        Map<String, Object> variables = variablesOf(params);
        RenderedTemplate rendered = render(name, variables);
        TemplateDefinition definition = registry.get(name);

        List<Map<String, Object>> sections = new ArrayList<>();
        for (RenderedSection section : rendered.sections()) {
            Map<String, Object> item = new LinkedHashMap<>();
            item.put("role", section.role());
            item.put("content", section.text());
            sections.add(item);
        }

        Map<String, Object> out = new LinkedHashMap<>();
        out.put("template", name);
        out.put("delimiters", delimiterLabel(definition));
        out.put("roles", definition.sections().stream().map(TemplateDefinition.Section::role).toList());
        out.put("requiredVariables", definition.variables());
        out.put("variables", variables);
        // 归一化后的变量表:别名补齐之后,模板里每个变量都有值了
        out.put("resolvedVariables", registry.resolve(name, variables));
        out.put("sections", sections);
        out.put("rendered", rendered.sections().isEmpty() ? "" : rendered.sections().get(0).text());
        // 最终 Prompt 的消息结构(系统角色 + 各角色段)
        out.put("prompt", PromptSupport.describe(buildPrompt(rendered, system)));
        return out;
    }

    /**
     * 模板清单 —— 每个模板的名字、定界符、角色、占位符、原文。
     *
     * <p>「加模板 = 放文件」:往 {@code src/main/resources/prompts/} 丢一个 {@code xxx.st},
     * 重启后这里就会多一条,Java 不用改。
     */
    @GetMapping("/templates")
    public List<Map<String, Object>> templates() {
        List<Map<String, Object>> out = new ArrayList<>();
        for (String name : registry.names()) {
            TemplateDefinition definition = registry.get(name);
            Map<String, Object> item = new LinkedHashMap<>();
            item.put("name", definition.name());
            item.put("delimiters", delimiterLabel(definition));
            item.put("roles", definition.sections().stream().map(TemplateDefinition.Section::role).toList());
            item.put("variables", definition.variables());
            item.put("content", definition.sections().stream()
                    .map(TemplateDefinition.Section::content).toList());
            out.add(item);
        }
        return out;
    }

    // ────────────────────────── 内部方法 ──────────────────────────

    /**
     * 组装 Prompt:系统角色 + 模板的其它角色段。
     *
     * <p><b>系统角色消息 = 「身份」+ 输出格式规则</b>,身份按这个顺序取:
     * <ol>
     *   <li>{@code ?system=} 参数(临时换角色,优先级最高 —— 传了就等于替换模板自带的身份)</li>
     *   <li>模板里的 {@code #!role=system} 段</li>
     *   <li>默认身份({@link ChatClientConfig#DEFAULT_ROLE})</li>
     * </ol>
     * 输出格式规则({@link ChatClientConfig#FORMAT_RULES})永远保留 ——
     * 那几条是跟前端渲染器对着写的,丢了页面排版就散架了。
     *
     * <p><b>其它角色段</b>(user / assistant)按模板里的顺序原样带上:
     * user 是本轮输入,assistant 可以是 few-shot 示例里的「示范回答」。
     */
    private Prompt buildPrompt(RenderedTemplate rendered, String system) {
        List<Message> messages = new ArrayList<>();

        String identity = null;
        if (system != null && !system.isBlank()) {
            identity = system.trim();
        } else {
            for (RenderedSection section : rendered.sections()) {
                if ("system".equals(section.role())) {
                    identity = section.text();
                    break;
                }
            }
        }
        if (identity == null) {
            // 没有自定义身份 → 用全局默认身份(已经是「身份 + 格式规则」拼好的)
            messages.add(new SystemMessage(ChatClientConfig.DEFAULT_SYSTEM));
        } else {
            messages.add(new SystemMessage(identity + "\n\n" + ChatClientConfig.FORMAT_RULES));
        }

        // 模板的其它角色段:user / assistant 原样带上(系统段已经作为身份消费掉了)
        for (RenderedSection section : rendered.sections()) {
            if ("system".equals(section.role())) {
                continue;
            }
            messages.add(section.message());
        }
        return new Prompt(messages);
    }

    /** 把 query 参数转成模板变量(剔除保留参数) */
    private Map<String, Object> variablesOf(Map<String, String> params) {
        Map<String, Object> variables = new LinkedHashMap<>();
        params.forEach((key, value) -> {
            if (!RESERVED_PARAMS.contains(key)) {
                variables.put(key, value);
            }
        });
        return variables;
    }

    /**
     * 渲染模板,顺便把「模板不存在 / 缺变量」翻译成对调用方友好的 HTTP 错误。
     *
     * <p>走 {@code ResponseStatusException} 的话,Spring Boot 的错误页会带上 message,
     * 前端能直接看到「缺少变量: lang」这种提示,而不是 500 + 一坨堆栈。
     */
    private RenderedTemplate render(String name, Map<String, Object> variables) {
        try {
            return registry.render(name, variables);
        } catch (TemplateNotFoundException e) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, e.getMessage(), e);
        } catch (MissingVariableException e) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, e.getMessage(), e);
        } catch (TemplateRenderException e) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, e.getMessage(), e);
        }
    }

    /** 定界符的人话描述 */
    private static String delimiterLabel(TemplateDefinition definition) {
        char[] delimiters = definition.delimiters();
        return String.valueOf(delimiters[0]) + delimiters[1];
    }
}
