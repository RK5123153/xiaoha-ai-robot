package com.quanxiaoha.xiaohaairobot.model.vo.customer;

import com.fasterxml.jackson.annotation.JsonAlias;
import jakarta.validation.constraints.NotBlank;
import lombok.Data;

/**
 * AI 客服提问的入参。
 *
 * <p>⚠️ <b>不接聊天记忆</b>:AI 客服这边是<b>无状态</b>的 ——
 * 每一问都独立地从知识库里检索答案,不接聊天记忆、也不归档到 {@code t_chat}。
 * 知识库问答本来就该「问一句答一句」,接着上一句的上下文反而容易跑偏。
 *
 * <p>⚠️ <b>{@code message} 是 {@code question} 的别名</b>(用 {@link JsonAlias} 挂上):
 * 教程那版的入参字段叫 {@code message},前端照着教程接的话也能直接用 ——
 * 两个名字映射到同一个字段,后端只有一份逻辑,不用为了兼容再写一个入参类。
 */
@Data
public class CustomerChatReqVO {

    /**
     * 用户的问题。
     *
     * <p>⚠️ 别名 {@code message}:教程里的字段名,前端传哪个都认。
     */
    @NotBlank(message = "问题不能为空")
    @JsonAlias("message")
    private String question;

    /**
     * 对话 ID(教程里的字段名)。
     *
     * <p>⚠️ <b>本项目不用它做上下文</b>:客服问答是无状态的(见类注释),
     * 这里只用来把同一轮问答的日志串起来 —— 前端传不传都不影响作答。
     */
    private String chatId;

    /** 知识库 ID;null = 查全部知识库 */
    private Long kbId;

    /** 用哪个模型(留空 = 默认模型) */
    private String model;

    /** 检索取几条;留空 = 用配置的默认值 */
    private Integer topK;

    /**
     * 温度值;留空 = 用配置里的值(默认 0)。
     *
     * <p>⚠️ 客服场景默认 0:同一个问题要给出同一个答案,别让模型自由发挥。
     */
    private Double temperature;
}
