package com.quanxiaoha.xiaohaairobot.controller;

import com.quanxiaoha.xiaohaairobot.config.ChatClientConfig;
import com.quanxiaoha.xiaohaairobot.config.ChatModelRouter;
import com.quanxiaoha.xiaohaairobot.config.ChatModelRouter.Resolved;
import com.quanxiaoha.xiaohaairobot.config.PromptTemplateRegistry;
import com.quanxiaoha.xiaohaairobot.config.PromptTemplateRegistry.MissingVariableException;
import com.quanxiaoha.xiaohaairobot.config.PromptTemplateRegistry.TemplateDefinition;
import com.quanxiaoha.xiaohaairobot.config.PromptTemplateRegistry.TemplateNotFoundException;
import com.quanxiaoha.xiaohaairobot.support.ChatContentSupport;
import com.quanxiaoha.xiaohaairobot.support.SseChatSupport;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.annotation.Resource;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.ai.chat.messages.SystemMessage;
import org.springframework.ai.chat.messages.UserMessage;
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
 * <p><b>接口</b>:
 * <ul>
 *   <li>{@code GET /v7/ai/generateStream} —— 智能代码生成(流式)。
 *       <b>除保留参数外的所有 query 参数都会当作模板变量</b>,
 *       所以教程里的写法原样可用:
 *       {@code ?template=code-assistant&message=编写一个冒泡排序&lang=Java}</li>
 *   <li>{@code POST /v7/ai/generate} —— 同步版,变量放 JSON body(适合多行文本)</li>
 *   <li>{@code GET /v7/ai/template} —— 只渲染、不调模型,预览最终提示词</li>
 *   <li>{@code GET /v7/ai/templates} —— 模板清单(名字 + 占位符)</li>
 * </ul>
 *
 * <p><b>保留参数</b>(不会当成模板变量):{@code template}(选哪个模板)、{@code model}(选模型)、
 * {@code system}(换系统角色)。
 *
 * <p><b>提示词长什么样</b>:渲染结果作为<b>用户角色消息</b>发出去,
 * 前面再拼上本项目统一的系统角色(输出格式约定):
 * <pre>
 *   [SystemMessage] 你是一个专业、友好的 AI 助手 + 输出格式规则
 *   [UserMessage]   你是一位资深 Java 开发工程师。请严格遵循以下要求编写代码:...
 * </pre>
 *
 * <p>调用示例:
 * <ul>
 *   <li>http://localhost:8080/v7/ai/generateStream?message=编写一个冒泡排序&amp;lang=Java</li>
 *   <li>http://localhost:8080/v7/ai/generateStream?template=translator&amp;sourceLang=中文&amp;targetLang=英文&amp;text=你好</li>
 *   <li>http://localhost:8080/v7/ai/templates</li>
 * </ul>
 */
@RestController
@RequestMapping("/v7/ai")
@Tag(name = "对话 · 提示词模板", description = "/v7/ai/** —— 从 .st 文件加载提示词模板,填变量后发给模型")
public class PromptTemplateController {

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
     * SSE 整条流的超时(毫秒),来自 {@code app.sse-timeout-ms}。
     */
    @Value("${app.sse-timeout-ms:300000}")
    private long sseTimeoutMs;

    /**
     * 智能代码生成(流式)—— 教程里的「智能代码生成器」。
     *
     * <p>调用示例:
     * <pre>
     *   GET /v7/ai/generateStream?message=编写一个冒泡排序&amp;lang=Java
     *   GET /v7/ai/generateStream?template=code-assistant&amp;message=...&amp;lang=Java
     * </pre>
     *
     * <p>除保留参数外的所有 query 参数都会当作模板变量,所以换模板只要改 {@code template},
     * 变量名跟着模板走(比如 translator 模板要的是 sourceLang / targetLang / text)。
     *
     * @param template 模板名(默认 code-assistant)
     * @param model    模型标识,与其他路径同一套路由规则
     * @param system   系统角色(可选):不传用全局默认身份
     * @param params   其余 query 参数 = 模板变量
     */
    @GetMapping(value = "/generateStream", produces = MediaType.TEXT_EVENT_STREAM_VALUE)
    public SseEmitter generateStream(
            @RequestParam(value = "template", defaultValue = DEFAULT_TEMPLATE) String template,
            @RequestParam(value = "model", defaultValue = "") String model,
            @RequestParam(value = "system", defaultValue = "") String system,
            @RequestParam Map<String, String> params) {
        Map<String, Object> variables = variablesOf(params);
        String rendered = render(template, variables);

        Resolved r = router.resolve(model);
        log.info("[v7-stream] template={} provider={} model={} variables={}",
                template, r.provider(), r.model(), variables.keySet());
        ChatModel chatModel = router.chatModelOf(r);

        // 整条流的总时限(app.sse-timeout-ms,默认 5 分钟)
        SseEmitter emitter = new SseEmitter(sseTimeoutMs);

        SseChatSupport.pump(chatModel.stream(buildPrompt(rendered, system)), emitter,
                answer -> {
                    // 本路径无状态,不需要写回记忆
                },
                reason -> log.warn("[v7-stream] 没有正文输出,template={} finishReason={}",
                        template, reason));

        return emitter;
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
        @SuppressWarnings("unchecked")
        Map<String, Object> variables = (Map<String, Object>) body.getOrDefault("variables", Map.of());
        String model = String.valueOf(body.getOrDefault("model", ""));
        String system = String.valueOf(body.getOrDefault("system", ""));

        String rendered = render(template, variables);

        Resolved r = router.resolve(model);
        log.info("[v7-sync] template={} provider={} model={} variables={}",
                template, r.provider(), r.model(), variables.keySet());
        ChatModel chatModel = router.chatModelOf(r);

        ChatResponse response = chatModel.call(buildPrompt(rendered, system));
        // ⚠️ 取正文要取最后一个 Generation(见 ChatContentSupport),getResult() 拿到的是思考草稿
        String answer = ChatContentSupport.extractAnswer(response);
        if (answer.isBlank()) {
            String reason = ChatContentSupport.extractFinishReason(response);
            log.warn("[v7-sync] 没有正文输出,template={} finishReason={}", template, reason);
            throw new ResponseStatusException(HttpStatus.INTERNAL_SERVER_ERROR,
                    ChatContentSupport.emptyAnswerTip(reason));
        }
        return answer;
    }

    /**
     * 只渲染、不调模型 —— 预览这次会发给模型的完整提示词。
     *
     * <p>排查模板问题(变量填错、格式不对)时比看日志方便:返回模板原文、填进去的变量、
     * 渲染结果三样都在。
     */
    @GetMapping("/template")
    public Map<String, Object> template(
            @RequestParam(value = "template", defaultValue = DEFAULT_TEMPLATE) String name,
            @RequestParam Map<String, String> params) {
        Map<String, Object> variables = variablesOf(params);
        String rendered = render(name, variables);
        TemplateDefinition definition = registry.get(name);

        Map<String, Object> out = new LinkedHashMap<>();
        out.put("template", name);
        out.put("requiredVariables", definition.variables());
        out.put("variables", variables);
        // 归一化后的变量表:别名补齐之后,模板里每个变量都有值了
        out.put("resolvedVariables", registry.resolve(name, variables));
        out.put("content", definition.content());
        out.put("rendered", rendered);
        return out;
    }

    /**
     * 模板清单 —— 每个模板的名字、占位符、原文。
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
            item.put("variables", definition.variables());
            item.put("content", definition.content());
            out.add(item);
        }
        return out;
    }

    // ────────────────────────── 内部方法 ──────────────────────────

    /**
     * 组装 Prompt:系统角色 + 渲染出来的模板文本(用户角色)。
     *
     * <p>模板文本走<b>用户角色</b> —— 这跟教程里 {@code promptTemplate.create(map)} 的行为一致
     * ({@code new Prompt(String)} 内部就是包成 UserMessage)。
     * 想要「角色说明」落在系统消息上,Spring AI 也提供了 {@code SystemPromptTemplate},
     * 换成它 {@code create()} 出来的就是 SystemMessage。
     */
    private Prompt buildPrompt(String rendered, String system) {
        return new Prompt(List.of(
                new SystemMessage(ChatClientConfig.composeSystem(system)), // 系统角色:输出格式约定
                new UserMessage(rendered)));                             // 用户角色:模板渲染出来的正文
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
    private String render(String name, Map<String, Object> variables) {
        try {
            return registry.render(name, variables);
        } catch (TemplateNotFoundException e) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, e.getMessage(), e);
        } catch (MissingVariableException e) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, e.getMessage(), e);
        }
    }
}
