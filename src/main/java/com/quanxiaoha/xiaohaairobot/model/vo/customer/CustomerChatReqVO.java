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
 *
 * <p>⚠️ <b>和路径的处理不一样,故意留着</b>:路径那边(同一个接口挂两条路径)会让人
 * 不知道该用哪条、接口文档也凭空多出一倍条目,所以<b>路径只留一条</b>;
 * 而字段别名<b>只在请求体里</b>、接口文档上显示的还是 {@code question} 一个字段,
 * 不存在「两个入口」的歧义 —— 留着它,只是让照着教程写的请求也能跑通。
 */
@Data
public class CustomerChatReqVO {

    /**
     * 用户的问题(标准名)。
     *
     * <p>⚠️ 别名 {@code message}:教程里的字段名,前端传哪个都认,后端只有这一个字段。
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

    /**
 * 知识库 ID —— <b>检索只在这个知识库里进行</b>(多知识库业务隔离)。
 *
 * <p>⚠️ <b>null = 查全部知识库</b>:不按库过滤时,所有库的内容都会进上下文。
 * 前端一定会带上(下拉框选的),留着 null 是为了兼容「不选知识库」的老调用。
 */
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
