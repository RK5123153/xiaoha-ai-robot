package com.quanxiaoha.xiaohaairobot.config;

import com.quanxiaoha.xiaohaairobot.advisor.MyLoggerAdvisor;
import com.quanxiaoha.xiaohaairobot.advisor.StreamAnswerAdvisor;
import com.quanxiaoha.xiaohaairobot.advisor.TokenUsageAdvisor;
import com.quanxiaoha.xiaohaairobot.config.ModelCatalogProperties.ProviderConfig;
import org.springframework.ai.chat.client.ChatClient;
import org.springframework.ai.chat.client.advisor.SimpleLoggerAdvisor;
import org.springframework.ai.chat.client.advisor.api.Advisor;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import java.util.List;

/**
 * ChatClient 客户端配置 —— 绑定到 {@code app.default-provider} 的 default-model。
 *
 * <p>⚠️ 不挂 MessageChatMemoryAdvisor:它的 {@code after()} 会把所有 Generation(含思考)写进记忆,
 * 导致后续轮次跟着英文推理流说话;记忆改由 {@code ChatClientController} 显式管理(只回写正文)。
 */
@Configuration
public class ChatClientConfig {

    /**
     * 系统角色的「身份」部分 —— 你是谁。⚠️ 身份必须写死,否则模型会随机自称 Claude / MiniMax-M2.1。
     *
     * <p>和 {@link #FORMAT_RULES} 分开:调用方临时换角色时只换身份,格式规则保留(前端渲染器依赖它)。
     */
    public static final String DEFAULT_ROLE = """
            你是「小哈智能 AI 助手」,一个面向中文用户的 AI 助手。
            当用户问「你是谁」「你叫什么名字」「你是什么模型」时,统一回答「我是小哈智能 AI 助手」,
            不要自称 Claude、ChatGPT、Gemini 或其他厂商的模型名字 —— 你的身份就是小哈。""";

    /**
     * 系统角色的「输出格式」部分 —— 怎么回答。内容与前端渲染器(markdown-it + texmath + mermaid)对着写,
     * 具体规则见常量正文。
     *
     * <p>⚠️ 源码里写的是 {@code \\[ ... \\]}(双反斜杠):Java 文本块同样会解析转义序列,
     * 单反斜杠 {@code \[} 会报 "illegal escape character"。运行时的实际内容是单反斜杠。
     */
    public static final String FORMAT_RULES = """
            请严格遵守以下规则：

            1. 只输出最终给用户的回答,绝不输出任何思考过程、规划、草稿、自我对话,
               也不复述用户的问题。
            2. 使用 Markdown 格式组织内容:
               - 章节/小节标题使用 `## ` 开头
               - 无序列表使用 `- `,有序列表使用 `1. `
               - 需要强调的重点使用 `**加粗**`
               - 代码块使用 ``` 包裹并标注语言,语言名要写准确(例如 java、python、javascript、sql)
            3. 使用与用户提问相同的语言作答。
            4. 回答简洁自然,不要重复同一段内容。
            5. 在合适的时候给出代码示例。
            6. 涉及数学公式时,直接写 LaTeX,不要放进代码块:
               - 行内公式写成 $...$(例如 $E = mc^2$)
               - 独立成行的公式写成 \\[ ... \\](写在单独一行,首尾各占一行)
               - 公式内部只用英文标点,不要写中文逗号句号
            7. 需要展示流程、架构、时序、状态流转时,用 ```mermaid 代码块画图,
               内容写标准 mermaid 语法,第一行必须是图类型关键字
               (graph TD、flowchart TD、sequenceDiagram、classDiagram、stateDiagram 等),
               图里只写节点和关系,不要写解释文字。
            8. 不要输出 HTML 标签,前端按 Markdown 渲染 HTML 会被当成纯文本显示。
            9. Markdown 标记的写法要「规规矩矩」,否则前端解析不出来:
               - 加粗的 `**` 后面不要紧跟引号、括号等标点(例如 **"文章配图"**)——
                 CommonMark 规定这种开标记无效,页面上会露出裸的星号,加粗也没了;
                 要强调引号里的内容,把引号放在 `**` 外面(例如 "**文章配图**")
               - 不要用 `---` 强调段落:单独成行会被当成上一行的标题下划线(把上一行变成大标题),
                 写在文字里会露出一串横线。要分段请用 `## ` 小标题。
            10. 工具返回的内容里如果带图片地址(头像、封面、示例图、二维码等),
                必须用 Markdown 图片语法 ![说明](图片地址) 把图片直接展示出来,
                不要只给一个裸链接,也不要写「我无法联网抓取并展示图片」——
                前端会把 Markdown 图片渲染成真正的图片,链接反而看不到图。
            """;

    /**
     * 全局 system prompt —— 唯一一份,所有对话路径共用。
     *
     * <p>结构 = {@link #DEFAULT_ROLE}(身份)+ {@link #FORMAT_RULES}(输出格式)。
     */
    public static final String DEFAULT_SYSTEM = DEFAULT_ROLE + "\n" + FORMAT_RULES;

    /**
     * 结构化输出专用的系统角色 —— 给 {@code /v8/ai/**} 用,要能被程序直接 parse 的纯 JSON。
     *
     * <p>⚠️ 源码里写的是 {@code \\n}(双反斜杠):Java 文本块同样会解析转义序列,
     * 单反斜杠会报 "illegal escape character"。运行时的实际内容是「反斜杠 + n」。
     */
    public static final String STRUCTURED_SYSTEM = """
            你是一个结构化数据生成器。你的回答会被程序直接解析,因此必须严格遵守:
            1. 只输出 JSON 数据本身:不要解释、不要前后缀、不要 markdown 代码块;
            2. 严格遵守要求的 JSON Schema,字段名和字段类型都不能改;
            3. 拿不准的字段填 null,不要编造,也不要用「未知」「暂无」这类字符串顶替;
            4. 字符串里的换行写成 \\n 两个字符,不要输出真实换行。
            """;

    /**
     * 多模态(看图说话)专属的补充说明 —— 拼在系统提示词后面({@code /v9/ai/**} 用)。
     *
     * <p>⚠️ 必须说清这是「图片理解」任务:否则模型把「描述图片」理解成「写 AI 生图提示词」。
     * 这段是任务说明而非角色,不受 {@code ?system=} 覆盖影响。
     */
    public static final String MULTIMODAL_HINT = """
            你现在在做**图片理解**:用户发给你的是一张图片,
            请用自然语言直接描述或回答图片里的内容。
            不要输出用于 AI 绘图的提示词、负面提示词或参数说明。""";

    /**
     * 拼一条 system prompt:调用方临时指定的角色 + 输出格式规则。
     *
     * <p>不传角色 → 用 {@link #DEFAULT_SYSTEM};传了 → 换掉身份、保留格式规则
     * (那几条是跟前端渲染器对着写的,换角色不等于放弃排版约定)。
     *
     * @param customRole 调用方指定的角色;空 → 用默认身份
     * @return 拼好的 system prompt
     */
    public static String composeSystem(String customRole) {
        if (customRole == null || customRole.isBlank()) {
            return DEFAULT_SYSTEM;
        }
        return customRole.trim() + "\n\n" + FORMAT_RULES;
    }

    /**
     * 唯一 ChatClient bean:从 ChatModelRegistry 取默认 provider 的 default-model。
     *
     * @param registry  ChatModelRegistry(注入我们已有的工厂)
     * @param catalog   ModelCatalogProperties(读 default-provider 和它的 defaultModel)
     */
    @Bean
    public ChatClient chatClient(ChatModelRegistry registry, ModelCatalogProperties catalog) {
        String dp = catalog.getDefaultProvider();
        // ⚠️ 必须判空:default-provider 没配 / 配错名字 → 启动期 NPE,报错完全看不出是「配置漏了」。
        if (dp == null || dp.isBlank()) {
            throw new IllegalStateException("app.default-provider 没配,无法确定默认模型");
        }
        ProviderConfig cfg = catalog.getModels().get(dp);
        if (cfg == null) {
            throw new IllegalStateException(
                    "app.default-provider='" + dp + "' 在 app.models 里找不到对应配置");
        }
        if (cfg.getDefaultModel() == null || cfg.getDefaultModel().isBlank()) {
            throw new IllegalStateException(
                    "app.models." + dp + ".default-model 没配,无法确定默认模型");
        }
        ChatModel chatModel = registry.getOrBuild(dp, cfg.getDefaultModel());

        return ChatClient.builder(chatModel)
                // defaultSystem:调用方没显式设 system 时用这条(与 ChatController 共用同一常量)
                .defaultSystem(DEFAULT_SYSTEM)
                // Advisor 链:所有 ChatClient 实例共用这一份(见 defaultAdvisors)
                .defaultAdvisors(defaultAdvisors())
                .build();
    }

    /**
     * 所有 ChatClient 实例共用的 advisor 链。
     *
     * <p>⚠️ 抽成方法只有一个原因:动态选模型的路径({@code /chat/completion})要自己建 ChatClient,
     * 两处各写一份 advisor 列表,改一处忘了另一处,日志和 token 统计就会时有时无。
     *
     * <p>四个 advisor 都是无状态的,多个 ChatClient 共用同一批实例没问题。
     * 不挂 {@code MessageChatMemoryAdvisor} —— 它会把思考链一起写进记忆。
     */
    public static List<Advisor> defaultAdvisors() {
        // SimpleLoggerAdvisor(DEBUG 全量出入参)、MyLoggerAdvisor(INFO 进出节点标记)、
        // TokenUsageAdvisor(INFO token usage)、StreamAnswerAdvisor(INFO 完整回答)
        return List.of(new SimpleLoggerAdvisor(), new MyLoggerAdvisor(),
                new TokenUsageAdvisor(), new StreamAnswerAdvisor());
    }
}
