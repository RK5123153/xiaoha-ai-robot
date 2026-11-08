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
     * 唯一 ChatClient bean:从 ChatModelRegistry 取默认 provider 的 default-model。
     *
     * @param registry  ChatModelRegistry(注入我们已有的工厂)
     * @param catalog   ModelCatalogProperties(读 default-provider 和它的 defaultModel)
     */
    @Bean
    public ChatClient chatClient(ChatModelRegistry registry, ModelCatalogProperties catalog) {
        String dp = catalog.getDefaultProvider();
        ProviderConfig cfg = catalog.getModels().get(dp);
        ChatModel chatModel = registry.getOrBuild(dp, cfg.getDefaultModel());

        return ChatClient.builder(chatModel)
                // defaultSystem:调用方没显式设 system 时,用这条做"角色背景 + 输出格式约束"
                // 与 ChatController.SYSTEM_PROMPT 保持一致
                .defaultSystem("""
                        你是一个专业、友好的 AI 助手。请严格遵守以下规则：

                        1. 只输出最终给用户的回答,绝不输出任何思考过程、规划、草稿、自我对话,
                           也不复述用户的问题。
                        2. 使用 Markdown 格式组织内容:
                           - 章节/小节标题使用 `## ` 开头
                           - 无序列表使用 `- `,有序列表使用 `1. `
                           - 需要强调的重点使用 `**加粗**`
                           - 代码块使用 ``` 包裹并标注语言
                        3. 使用与用户提问相同的语言作答。
                        4. 回答简洁自然,不要重复同一段内容。
                        5. 在合适的时候给出代码示例。
                        """)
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
