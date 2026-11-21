package com.quanxiaoha.xiaohaairobot.config;

import com.quanxiaoha.xiaohaairobot.advisor.MyLoggerAdvisor;
import com.quanxiaoha.xiaohaairobot.advisor.TokenUsageAdvisor;
import com.quanxiaoha.xiaohaairobot.config.ModelCatalogProperties.ProviderConfig;
import org.springframework.ai.chat.client.ChatClient;
import org.springframework.ai.chat.client.advisor.SimpleLoggerAdvisor;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/**
 * ChatClient 客户端配置 —— Spring AI 提供的"高层门面",把 ChatModel 差异封装掉。
 *
 * <p>和 ChatController(直接拿 ChatModel)的区别:
 * <ul>
 *   <li><b>ChatModel 路径</b>(/ai/...)：能精细控制 metadata(拿 reasoning 之类)、按 (provider, model) 路由,功能多</li>
 *   <li><b>ChatClient 路径</b>(/v2/ai/...)：写法更简洁统一,<code>chatClient.prompt().user(m).call().content()</code> 一句话搞定;
 *       代价是 metadata 被封装掉,看不到 reasoning 这种细粒度信息</li>
 * </ul>
 *
 * <p>当前绑定到 {@code app.default-provider} 的 default-model 上 —— 跟 ChatController 默认行为对齐(默认 minimax:M3)。
 * 想做成"按 provider 切多个 ChatClient"在 {@link ChatModelRegistry} 上扩展即可,这里不展开。
 *
 * <p><b>为什么不挂 MessageChatMemoryAdvisor</b>:
 * 该 advisor 的 {@code after()} 会把响应的<b>所有 Generation</b> 无差别写进 ChatMemory。
 * Anthropic 协议(minimax)开启 extended thinking 后,响应里同时存在「思考 Generation」与「正文 Generation」,
 * 英文思考草稿因此被当成助手消息落盘 —— 下一轮模型看到"上一条助手回复是大段英文推理",就跟着用英文思考、
 * 英文作答,形成自我强化的污染循环。
 * <p>替代方案:记忆改由 {@code ChatClientController} 显式管理(<b>只回写正文</b>),
 * 详见该类注释与 {@code ChatContentSupport}。
 */
@Configuration
public class ChatClientConfig {

    /**
     * 系统角色的「身份」部分 —— <b>你是谁</b>。
     *
     * <p>和 {@link #FORMAT_RULES} 分开,是给「接口里临时换角色」用的:
     * 调用方临时指定「扮演客服」时,换掉的是身份,{@code FORMAT_RULES} 保留
     * (前端渲染器依赖它,丢了 Markdown / LaTeX / mermaid 的约定,页面就散架了)。
     *
     * <p>⚠️ <b>身份必须写死,不能让模型自己临场发挥</b>:
     * 原来这里只写「你是一个专业、友好的 AI 助手」—— 说了「扮演什么角色」,
     * 没说「你是谁」,模型就只能从训练数据里瞎猜一个名字。
     * 实测同一个问题(MiniMax-M3,问「你是谁」)连问三次,三个答案:
     * 「我是 Claude」「我是 MiniMax-M2.1」「我是一个 AI 助手」——
     * 纯幻觉,而且随机(温度 0.8),复现不了也追不了。
     * 中文互联网上「我是 Claude」的语料最多,所以它最爱答这句。
     *
     * <p>前端首条欢迎语写的是「我是小哈智能 AI 助手」,后端这里必须跟它一致 ——
     * 否则界面上会出现「欢迎语说小哈、模型自称 Claude」的自相矛盾。
     */
    public static final String DEFAULT_ROLE = """
            你是「小哈智能 AI 助手」,一个面向中文用户的 AI 助手。
            当用户问「你是谁」「你叫什么名字」「你是什么模型」时,统一回答「我是小哈智能 AI 助手」,
            不要自称 Claude、ChatGPT、Gemini 或其他厂商的模型名字 —— 你的身份就是小哈。""";

    /**
     * 系统角色的「输出格式」部分 —— <b>怎么回答</b>。
     *
     * <p><b>prompt 是和前端渲染器对着写的</b>(前端仓库 xiaoha-ai-robot-vue3,
     * {@code src/utils/markdown.js} + {@code src/utils/mermaid.js}):
     * <ul>
     *   <li>公式 → 直接写 LaTeX:<b>行内 {@code $...$}</b>、<b>块级 {@code \[ ... \]}</b>。
     *       前端用 markdown-it-texmath 的 {@code dollars} / {@code brackets} 两种分隔符;
     *       <b>不要</b>把公式包进 {@code ```latex} 代码块 —— 那种只是"公式源码"兜底渲染。</li>
     *   <li>流程图 → 用 {@code ```mermaid} 代码块,<b>第一行必须是图类型关键字</b>
     *       (graph / flowchart / sequenceDiagram / classDiagram / stateDiagram 等)。
     *       前端靠第一行有意义的代码判断是不是 mermaid(会跳过 {@code %%} 注释行),
     *       不是关键字就退化成普通代码块,不会出图。</li>
     *   <li>代码块 → 语言名写准确(java / python / javascript / sql ...),前端只注册了 14 种语言,
     *       写别的语言名不报错,只是不高亮。</li>
     *   <li>不要输出 HTML:前端 markdown-it 配的是 {@code html: false}(防 XSS),
     *       HTML 会被转义成纯文本显示。</li>
     * </ul>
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
     * 全局 system prompt —— <b>唯一一份</b>,所有对话路径共用。
     *
     * <p>结构 = {@link #DEFAULT_ROLE}(身份)+ {@link #FORMAT_RULES}(输出格式)。
     *
     * <p><b>为什么放在这里、而不是各个类各写一份</b>:
     * {@code /v2/ai/...}(ChatClientController,前端实际走这条)、
     * {@code /ai/...}(ChatController)、{@code /v3/ai/...}(PromptController)
     * 必须用<b>完全一致</b>的 prompt,否则同一个问题在不同路径上会得到不同的排版/渲染效果。
     * 以前是两个文件各存一份,改一处忘另一处就会漂移;
     * 现在大家都引用这个常量,内容天然一致。
     */
    public static final String DEFAULT_SYSTEM = DEFAULT_ROLE + "\n" + FORMAT_RULES;

    /**
     * <b>结构化输出专用</b>的系统角色 —— 给 {@code /v8/ai/**} 用。
     *
     * <p>和 {@link #DEFAULT_SYSTEM} 分开,是因为两者要的东西正好相反:
     * <ul>
     *   <li>聊天场景要 Markdown / LaTeX / mermaid —— 好看、排版好</li>
     *   <li>结构化输出要的是<b>能被程序直接 parse 的纯 JSON</b> ——
     *       聊天式的排版规则反而是干扰(模型可能顺手加个「好的,以下是 JSON:」前缀)</li>
     * </ul>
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
     * <b>多模态(看图说话)专属的补充说明</b> —— 拼在系统提示词后面({@code /v9/ai/**} 用)。
     *
     * <p>⚠️ <b>为什么需要它</b>:光靠「请描述一下这张图片」这种问法,
     * MiniMax-M3 会把它理解成「帮我写一段用于 AI 生图的提示词」,
     * 吐出一堆「相似图片生成提示词 / 负面提示词 / 参数说明」——
     * 实测踩过(同样的图片,问「用一句话描述这张图片」它就正常描述了,
     * 问「请描述一下这张图片」它就跑去写提示词)。
     * 用户要的是「这张图里有什么」,得在系统提示词里<b>说清楚这是图片理解任务</b>。
     *
     * <p>⚠️ 这段是「任务说明」,不是「角色」——所以<b>不受 {@code ?system=} 覆盖影响</b>:
     * 调用方换了角色也不该把「你在看图」这件事丢掉。
     */
    public static final String MULTIMODAL_HINT = """
            你现在在做**图片理解**:用户发给你的是一张图片,
            请用自然语言直接描述或回答图片里的内容。
            不要输出用于 AI 绘图的提示词、负面提示词或参数说明。""";

    /**
     * 拼一条 system prompt:调用方临时指定的角色 + 输出格式规则。
     *
     * <p>不传角色(空串 / null)→ 用全局默认({@link #DEFAULT_SYSTEM});
     * 传了 → <b>换掉身份、保留格式规则</b>:
     * <pre>
     *   请你扮演一名犬小哈 Java 项目实战专栏的客服人员
     *
     *   请严格遵守以下规则：
     *   1. 只输出最终给用户的回答,...
     * </pre>
     *
     * <p>为什么保留格式规则:那几条是跟前端渲染器(markdown-it + texmath + mermaid)对着写的,
     * 换角色不等于放弃排版约定 —— 否则模型开始吐纯文本,前端页面就散架了。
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
        // ⚠️ 这里原来没判空:default-provider 没配 / 配错名字 → 启动期 NPE,
        //    报错信息完全看不出是「配置漏了」。改成明确的启动失败提示。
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
                // defaultSystem:调用方没显式设 system 时,用这条做"角色背景 + 输出格式约束"
                // 与 ChatController.SYSTEM_PROMPT 是同一份常量(引用 DEFAULT_SYSTEM),不会漂移
                .defaultSystem(DEFAULT_SYSTEM)
                // Advisor 链 —— 全局生效,所有 ChatClient 调用都过这条链
                //   SimpleLoggerAdvisor : Spring AI 内置,DEBUG 级打完整入参出参(yml 要开 debug)
                //   MyLoggerAdvisor      : 自定义,INFO 级打"进出节点"标记,sync / stream 都覆盖
                //   TokenUsageAdvisor    : 自定义,响应里读 token usage 打 INFO 日志
                // 注意:这里【不挂】MessageChatMemoryAdvisor —— 它会把思考链一起写进记忆,
                // 导致后续轮次模型跟着英文推理流说话。记忆由 ChatClientController 显式管理(只回写正文)。
                .defaultAdvisors(
                        new SimpleLoggerAdvisor(),
                        new MyLoggerAdvisor(),
                        new TokenUsageAdvisor()
                )
                .build();
    }
}
