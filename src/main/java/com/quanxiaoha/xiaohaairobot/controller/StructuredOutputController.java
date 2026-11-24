package com.quanxiaoha.xiaohaairobot.controller;

import com.quanxiaoha.xiaohaairobot.config.ChatClientConfig;
import com.quanxiaoha.xiaohaairobot.config.ChatModelRouter;
import com.quanxiaoha.xiaohaairobot.config.ChatModelRouter.Resolved;
import com.quanxiaoha.xiaohaairobot.model.ActorFilmography;
import com.quanxiaoha.xiaohaairobot.model.Book;
import com.quanxiaoha.xiaohaairobot.support.ChatContentSupport;
import com.quanxiaoha.xiaohaairobot.support.LogSupport;
import com.quanxiaoha.xiaohaairobot.support.StreamAnswerLogger;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.annotation.Resource;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.ai.chat.messages.SystemMessage;
import org.springframework.ai.chat.messages.UserMessage;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.prompt.Prompt;
import org.springframework.ai.chat.prompt.PromptTemplate;
import org.springframework.ai.converter.BeanOutputConverter;
import org.springframework.ai.converter.ListOutputConverter;
import org.springframework.ai.converter.MapOutputConverter;
import org.springframework.ai.converter.StructuredOutputConverter;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;

import java.time.Year;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Function;

/**
 * 结构化输出 —— 让模型吐 JSON,直接变成 Bean / Map / List。
 *
 * <p>转换器干两件事:调用前把 {@code getFormat()} 的 JSON Schema 指令拼进提示词,调用后把文本 {@code convert(text)} 成目标对象;它只是「尽最大努力」,所以转换后还有一层业务校验,不合格返回 502 并带上模型的原始输出。
 * ⚠️ 不用 {@code ChatClient.entity()}:它内部取的是 {@code ChatResponse.getResult()}(<b>第一个</b> Generation),开着深度思考时那是思考草稿,拿去 parse JSON 必然失败 —— 这里统一用 {@link ChatContentSupport#extractAnswer} 取<b>最后一个</b> Generation。
 * <p>本路径无状态(不接 {@code ChatMemory}):结构化输出没有对话语义,记忆里存 JSON 反而会污染后续对话。
 */
@RestController
@RequestMapping("/v8/ai")
@Tag(name = "对话 · 结构化输出", description = "/v8/ai/** —— 模型输出 JSON,直接转成 Bean / Map / List")
public class StructuredOutputController {

    private static final Logger log = LoggerFactory.getLogger(StructuredOutputController.class);

    /** 模型路由:把 {@code ?model=} 解析成 (provider, 模型 ID) */
    @Resource
    private ChatModelRouter router;

    /**
     * 示例1:{@code BeanOutputConverter} —— 演员代表作({@link ActorFilmography} 是 record,转换器按它生成 JSON Schema)。
     */
    @GetMapping("/actor/films")
    public ActorFilmography actorFilms(
            @RequestParam(value = "name", defaultValue = "周星驰") String name,
            @RequestParam(value = "model", defaultValue = "") String model) {
        return askForStructure(model,
                """
                        请为演员 {actor} 生成包含 5 部代表作的电影作品集,
                        只包含 {actor} 担任主演的电影,不要包含任何解释说明。
                        {format}
                        """,
                Map.of("actor", name),
                new BeanOutputConverter<>(ActorFilmography.class),
                films -> {
                    if (films.actor() == null || films.actor().isBlank()) {
                        return "actor 字段为空";
                    }
                    if (films.movies() == null || films.movies().isEmpty()) {
                        return "movies 列表为空";
                    }
                    if (films.movies().stream().anyMatch(m -> m == null || m.isBlank())) {
                        return "movies 列表里有空字符串";
                    }
                    return null;
                });
    }

    /**
     * 示例2:{@code MapOutputConverter} —— 编程语言信息(目标类型是 {@code Map<String,Object>},
     * 字段由提示词指定,Schema 只能约束「是个对象」,约束不了具体字段)。
     */
    @GetMapping("/language-info")
    public Map<String, Object> languageInfo(
            @RequestParam(value = "lang", defaultValue = "Java") String language,
            @RequestParam(value = "model", defaultValue = "") String model) {
        return askForStructure(model,
                """
                        请提供关于编程语言 {language} 的结构化信息,包含以下字段:
                        name (语言名称,字符串),
                        popularity (流行度排名,整数),
                        features (主要特性,字符串数组),
                        releaseYear (首次发布年份,整数)。
                        不要包含任何解释说明,直接输出 JSON 格式数据。
                        {format}
                        """,
                Map.of("language", language),
                new MapOutputConverter(),
                info -> {
                    if (info.isEmpty()) {
                        return "结果为空";
                    }
                    if (!info.containsKey("name")) {
                        return "缺少 name 字段";
                    }
                    return null;
                });
    }

    /**
     * 示例3:{@code ListOutputConverter} —— 主要城市列表(格式指令不是 JSON,而是「用逗号分隔的列表」,
     * 转换器内部靠 {@code ConversionService} 按逗号切分)。
     */
    @GetMapping("/city-list")
    public List<String> cityList(
            @RequestParam(value = "country", defaultValue = "中国") String country,
            @RequestParam(value = "model", defaultValue = "") String model) {
        return askForStructure(model,
                """
                        列出 {country} 的 8 个主要城市名称。
                        不要包含任何编号、解释或其他文本,直接输出城市名称列表,用英文逗号分隔。
                        {format}
                        """,
                Map.of("country", country),
                new ListOutputConverter(),
                cities -> (cities == null || cities.isEmpty()) ? "城市列表为空" : null);
    }

    /**
     * 示例4:{@code BeanOutputConverter} + 普通 bean —— 书籍信息({@link Book} 是 Lombok {@code @Data} 的普通 bean,不是 record)。
     */
    @GetMapping("/book-info")
    public Book bookInfo(
            @RequestParam(value = "name", defaultValue = "三体") String bookTitle,
            @RequestParam(value = "model", defaultValue = "") String model) {
        return askForStructure(model,
                """
                        请提供关于书籍《{bookTitle}》的详细信息:
                        1. 作者姓名
                        2. 出版年份
                        3. 主要类型(字符串数组)
                        4. 书籍描述(不少于 50 字)

                        不要包含任何解释说明,直接按指定格式输出。
                        {format}
                        """,
                Map.of("bookTitle", bookTitle),
                new BeanOutputConverter<>(Book.class),
                book -> {
                    if (book.getTitle() == null || book.getTitle().isBlank()) {
                        return "title 字段为空";
                    }
                    if (book.getPublishYear() == null) {
                        return "publishYear 字段为空";
                    }
                    int max = Year.now().getValue() + 1;
                    if (book.getPublishYear() < 1000 || book.getPublishYear() > max) {
                        return "publishYear 不合理:" + book.getPublishYear() + "(应在 1000 ~ " + max + " 之间)";
                    }
                    return null;
                });
    }

    // ────────────────────────── 内部方法 ──────────────────────────

    /**
     * 结构化输出的完整流程(四个接口共用):路由到 ChatModel → 把转换器的 {@code getFormat()} 当成变量填进提示词
     * → 调模型取<b>最后一个</b> Generation(正文,不是思考草稿)→ 转换 → 业务校验。
     *
     * @param model     模型标识(空 = 默认模型)
     * @param template  用户提示词模板,必须含 {@code {format}} 占位符
     * @param variables 模板变量(不含 format,这里会自动补上)
     * @param converter 结构化输出转换器
     * @param validator 业务校验:返回 null = 通过,返回字符串 = 不通过的原因
     */
    private <T> T askForStructure(String model,
                                  String template,
                                  Map<String, Object> variables,
                                  StructuredOutputConverter<T> converter,
                                  Function<T, String> validator) {
        Resolved r = router.resolve(model);
        ChatModel chatModel = router.chatModelOf(r);

        // 转换器的格式说明(JSON Schema 指令)也当成一个模板变量填进去
        Map<String, Object> vars = new LinkedHashMap<>(variables);
        vars.put("format", converter.getFormat());

        Prompt prompt = new Prompt(List.of(
                new SystemMessage(ChatClientConfig.STRUCTURED_SYSTEM), // 结构化场景专用的系统角色
                new UserMessage(new PromptTemplate(template).render(vars)))); // 用户消息:任务 + 格式指令

        log.info("[v8] provider={} model={} target={}", r.provider(), r.model(),
                converter.getClass().getSimpleName());

        ChatResponse response = chatModel.call(prompt);
        // 把完整回答打进日志(直连 ChatModel 的路径没有 advisor 链,只能在这里打)
        StreamAnswerLogger.logComplete(response);
        // ⚠️ 取最后一个 Generation:开着思考链时,第一个是思考草稿,拿去 parse JSON 必然失败
        String raw = ChatContentSupport.extractAnswer(response);
        if (raw.isBlank()) {
            String reason = ChatContentSupport.extractFinishReason(response);
            throw new ResponseStatusException(HttpStatus.BAD_GATEWAY,
                    "模型没有返回任何内容(finishReason=" + reason + "),无法做结构化转换");
        }

        T entity;
        try {
            entity = converter.convert(raw);
        } catch (RuntimeException e) {
            // 模型没按 Schema 输出 —— 把原始输出带出来,方便定位
            throw new ResponseStatusException(HttpStatus.BAD_GATEWAY,
                    "模型输出不是合法的 JSON,结构化转换失败:" + e.getMessage()
                            + "。原始输出(前 500 字):" + LogSupport.abbr(raw, 500), e);
        }

        String problem = validator.apply(entity);
        if (problem != null) {
            // 能 parse 但内容不合格 —— 这是「转换器只是尽最大努力」的那部分,靠业务校验兜住
            throw new ResponseStatusException(HttpStatus.BAD_GATEWAY,
                    "模型输出虽然能解析成 JSON,但不符合预期:" + problem
                            + "。原始输出(前 500 字):" + LogSupport.abbr(raw, 500));
        }
        return entity;
    }

}
