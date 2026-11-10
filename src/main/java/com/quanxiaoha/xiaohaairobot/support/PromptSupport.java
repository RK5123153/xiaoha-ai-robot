package com.quanxiaoha.xiaohaairobot.support;

import org.springframework.ai.chat.messages.Message;
import org.springframework.ai.chat.messages.MessageType;
import org.springframework.ai.chat.prompt.Prompt;

import java.util.ArrayList;
import java.util.List;

/**
 * Prompt / Message 的「说明书」工具 —— 把 Spring AI 的提示词容器摊开给人看。
 *
 * <p><b>Prompt 是什么</b>:一个容器,里面装着「一组 Message」+「可选的 ChatOptions」。
 * 组装好之后直接扔给 {@code ChatModel.call(prompt)} 或 {@code ChatModel.stream(prompt)}。
 *
 * <p><b>Message 是什么</b>:一条带角色的消息。角色由 {@link MessageType} 决定
 * (system / user / assistant / tool),模型据此判断「谁在说话、这条是干什么用的」。
 *
 * <p>本类不改变任何请求,只做「读」:把 Prompt 里的消息摊平成
 * {@link MessageView}(位置 + 角色 + 类型 + 文本),供 {@code /v3/ai/prompt} 展示,
 * 让调用方直观看到「我这次到底给模型喂了些什么」。
 */
public final class PromptSupport {

    private PromptSupport() {
    }

    /**
     * Prompt 里的一条消息。
     *
     * @param index      在 Prompt 里的位置(从 0 开始)
     * @param role       角色名:system / user / assistant / tool
     * @param messageType 消息类型:SYSTEM / USER / ASSISTANT / TOOL
     * @param content    消息正文
     */
    public record MessageView(int index, String role, String messageType, String content) {
    }

    /**
     * 一种角色的说明。
     *
     * @param role        角色名(发给模型时用的就是这个值)
     * @param messageType 枚举名
     * @param name        中文名
     * @param purpose     这个角色是干什么的
     */
    public record RoleDoc(String role, String messageType, String name, String purpose) {
    }

    /**
     * 把 Prompt 里的消息列表摊平成视图。
     *
     * @param prompt 提示词容器
     * @return 按原始顺序排列的消息视图(空 Prompt 返回空列表)
     */
    public static List<MessageView> describe(Prompt prompt) {
        if (prompt == null || prompt.getInstructions() == null) {
            return List.of();
        }
        List<Message> messages = prompt.getInstructions();
        List<MessageView> views = new ArrayList<>(messages.size());
        for (int i = 0; i < messages.size(); i++) {
            Message m = messages.get(i);
            views.add(new MessageView(i, roleOf(m), typeOf(m), textOf(m)));
        }
        return views;
    }

    /** 角色名:system / user / assistant / tool(取自 MessageType.getValue()) */
    public static String roleOf(Message message) {
        MessageType type = (message == null) ? null : message.getMessageType();
        return (type == null) ? "unknown" : type.getValue();
    }

    /** 消息类型名:SYSTEM / USER / ASSISTANT / TOOL */
    public static String typeOf(Message message) {
        MessageType type = (message == null) ? null : message.getMessageType();
        return (type == null) ? "UNKNOWN" : type.name();
    }

    /** 消息正文(取不到就当空串,别给前端吐 null) */
    public static String textOf(Message message) {
        if (message == null) {
            return "";
        }
        String text = message.getText();
        return (text == null) ? "" : text;
    }

    /**
     * 四种角色的说明书 —— 对应 {@link MessageType} 枚举的四个取值。
     *
     * <p>顺序按「一条对话里出现的先后」排:system → user → assistant → tool。
     */
    public static List<RoleDoc> roleCatalog() {
        return List.of(
                new RoleDoc(MessageType.SYSTEM.getValue(), MessageType.SYSTEM.name(), "系统角色",
                        "对话开始前给模型的指令:设定身份、行为与响应风格(例如「扮演一名客服」),"
                                + "以及输出格式约束。一条 Prompt 里通常只有一条。"),
                new RoleDoc(MessageType.USER.getValue(), MessageType.USER.name(), "用户角色",
                        "用户本轮的提问,构成 AI 回答的依据。"),
                new RoleDoc(MessageType.ASSISTANT.getValue(), MessageType.ASSISTANT.name(), "助手角色",
                        "AI 上一轮的回复。把它一起带上,模型才知道上文说了什么,多轮对话才连贯。"),
                new RoleDoc(MessageType.TOOL.getValue(), MessageType.TOOL.name(), "工具角色",
                        "外部工具(查天气、查数据库等)的调用结果回填给模型。"
                                + "本项目暂未接入函数调用,这里只作概念说明。"));
    }
}
