package com.quanxiaoha.xiaohaairobot.controller;

import com.quanxiaoha.xiaohaairobot.support.ChatSupport;
import com.quanxiaoha.xiaohaairobot.tools.McpToolGroups;
import com.quanxiaoha.xiaohaairobot.tools.ToolRegistry;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.annotation.Resource;
import org.springframework.ai.chat.messages.Message;
import org.springframework.http.MediaType;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import java.util.ArrayList;
import java.util.List;

/**
 * 「用外部工具对话」的入口 —— 教程里 MCP 章节的落点({@code /mcp/ai/**})。
 *
 * <p><b>和 {@code /v2/ai/**} 的区别</b>:那边要靠 {@code ?tools=xxx} 点名要哪些工具,
 * 这边<b>默认把所有 MCP 服务器的工具都打开</b> —— 前端做一个「地图助手 / 联网助手」
 * 模式时,直接指向这里就行,用户不用知道工具叫什么。
 *
 * <p>底层完全共用 {@link ChatSupport}:记忆怎么管、思考链怎么分流、SSE 协议长什么样,
 * 两个入口一模一样(复制一份迟早漂移 —— 本项目已经吃过这个亏)。
 *
 * <p>调用示例:
 * <ul>
 *   <li>{@code GET /mcp/ai/generateStream?message=合肥今天天气怎么样&chatId=1}</li>
 *   <li>{@code GET /mcp/ai/generate?message=2081926426 这个 QQ 号的头像&chatId=1}</li>
 * </ul>
 *
 * <p>⚠️ MCP 工具本身要能在服务端连上(见 {@code spring.ai.mcp.client.*});
 * 没连上时这个入口会因为「没有可用的 MCP 工具」而直接报错 —— 这是对的,
 * 总比让模型装作有工具、其实什么都查不到强。
 */
@RestController
@RequestMapping("/mcp/ai")
@Tag(name = "对话 · MCP 工具", description = "/mcp/ai/** —— 默认打开全部 MCP 工具的对话入口")
public class McpChatClientController {

    @Resource
    private ChatSupport chatSupport;

    /** 工具注册表(解析 ?tools=) */
    @Resource
    private ToolRegistry toolRegistry;

    /** MCP 服务器分组(决定这里默认打开哪些工具) */
    @Resource
    private McpToolGroups mcpGroups;

    /**
     * 流式对话:SSE 输出(和 /v2/ai/generateStream 协议一致)。
     *
     * @param message 问什么
     * @param chatId  会话 ID(上下文按它存)
     * @param system  临时换角色(可选)
     * @param tools   额外点名工具(可选):默认全开 MCP 工具,这里可以再指定
     */
    @GetMapping(value = "/generateStream", produces = MediaType.TEXT_EVENT_STREAM_VALUE)
    public SseEmitter generateStream(
            @RequestParam(value = "message", defaultValue = "现在是什么模型") String message,
            @RequestParam(value = "chatId", defaultValue = "default") String chatId,
            @RequestParam(value = "system", defaultValue = "") String system,
            @RequestParam(value = "tools", defaultValue = "") String tools) {
        List<Message> history = chatSupport.history(chatId);
        return chatSupport.stream(history, system, message, resolveTools(tools), chatId);
    }

    /**
     * 同步对话:一次性返回正文。
     */
    @GetMapping("/generate")
    public String generate(
            @RequestParam(value = "message", defaultValue = "现在是什么模型") String message,
            @RequestParam(value = "chatId", defaultValue = "default") String chatId,
            @RequestParam(value = "system", defaultValue = "") String system,
            @RequestParam(value = "tools", defaultValue = "") String tools) {
        List<Message> history = chatSupport.history(chatId);
        String answer = chatSupport.call(history, system, message, resolveTools(tools));
        chatSupport.remember(chatId, message, answer);
        return answer;
    }

    /**
     * 这次要带哪些工具。
     *
     * <p>默认 = <b>所有 MCP 服务器的工具</b>(这个入口的语义就是「用外部工具对话」)。
     * 传了 {@code tools} 就以它为准(可以只挑其中几个)。
     */
    private List<Object> resolveTools(String tools) {
        if (tools != null && !tools.isBlank()) {
            return toolRegistry.resolve(tools);
        }
        List<Object> resolved = new ArrayList<>();
        mcpGroups.groups().forEach((name, group) -> resolved.add(group.provider()));
        if (resolved.isEmpty()) {
            throw new org.springframework.web.server.ResponseStatusException(
                    org.springframework.http.HttpStatus.SERVICE_UNAVAILABLE,
                    "没有可用的 MCP 工具:检查 spring.ai.mcp.client.enabled 是不是打开了,"
                            + "以及配置的 MCP Server 是否在运行(连不上时应用启动就会失败)");
        }
        return resolved;
    }
}
