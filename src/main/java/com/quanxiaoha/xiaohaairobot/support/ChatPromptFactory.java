package com.quanxiaoha.xiaohaairobot.support;

import com.quanxiaoha.xiaohaairobot.config.ChatClientConfig;
import com.quanxiaoha.xiaohaairobot.config.ToolProperties;
import com.quanxiaoha.xiaohaairobot.tools.ToolCallBudget;
import org.springframework.ai.chat.client.ChatClient;
import org.springframework.ai.chat.messages.Message;
import org.springframework.ai.chat.prompt.ChatOptions;
import org.springframework.stereotype.Component;

import java.util.List;

/**
 * 请求组装工厂 —— 「这一轮要发给模型的完整请求长什么样」,只有这一处说了算。
 *
 * <p><b>为什么抽出来</b>:两条对话路径都要「历史 + 系统提示词 + 本轮提问 + 工具」这四样东西,
 * 以前各写一份:
 * <ul>
 *   <li>{@code /v2/ai/**}、{@code /mcp/ai/**} → {@code ChatSupport.spec()}</li>
 *   <li>{@code /chat/completion}(动态选模型) → {@code ChatCompletionService} 里内联的一段</li>
 * </ul>
 * 改一处忘了另一处,同一个问题走两个接口发给模型的请求就不一样了(项目自己的注释里
 * 写着「免得同一个问题走这个接口和走 /v2/ai 的日志格式不一样」—— 说的就是这件事)。
 *
 * <p>组装出来的 Prompt 顺序由 Spring AI 决定,固定是
 * <b>[system] + [历史] + [本轮提问]</b>(见 {@code DefaultChatClientUtils#toChatClientRequest}),
 * 所以调用顺序不用管,历史天然夹在中间。
 */
@Component
public class ChatPromptFactory {

    /** 工具相关配置(单次请求最多调几次工具) */
    private final ToolProperties toolProps;

    public ChatPromptFactory(ToolProperties toolProps) {
        this.toolProps = toolProps;
    }

    /**
     * 组装一次请求。
     *
     * @param client     本次用的 ChatClient(默认模型 or 动态路由出来的那个)
     * @param options    本次请求的采样参数(null = 用模型自带的默认参数)
     * @param history    历史对话(记忆里存的只有干净的正文)
     * @param systemRole 本次请求的系统角色(空 → 用全局默认身份)
     * @param userMessage 本轮用户提问
     * @param tools      要启用的工具(空 = 不启用,模型就是普通聊天)
     * @return 还没发出去的请求描述
     */
    public ChatClient.ChatClientRequestSpec build(ChatClient client, ChatOptions options,
                                                   List<Message> history, String systemRole,
                                                   String userMessage, List<Object> tools) {
        ChatClient.ChatClientRequestSpec spec = client.prompt()
                .messages(history)
                // 角色统一走 composeSystem:传了角色就换身份、保留格式规则;没传就用默认身份
                .system(ChatClientConfig.composeSystem(systemRole))
                .user(userMessage)
                // 工具调用预算:每次请求一个新的计数(见 ToolCallBudget 的说明)
                .toolContext(ToolCallBudget.newContext(toolProps.getMaxCallsPerRequest(),
                        toolProps.getMaxToolCallMillis()));

        if (options != null) {
            // ⚠️ ChatClient 要的是「构造器」而不是「构造好的选项」——
            //    new 一个空的 ChatOptions 会把 model / api_key / max_tokens 全丢掉,请求直接废掉。
            spec.options(options.mutate());
        }

        // ⚠️ tools 一个都不开时不要调 .tools(...):不传就是「模型看不到任何工具」。
        if (tools != null && !tools.isEmpty()) {
            spec.tools(tools.toArray());
        }
        return spec;
    }
}
