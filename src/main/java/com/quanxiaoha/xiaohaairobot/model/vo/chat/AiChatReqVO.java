package com.quanxiaoha.xiaohaairobot.model.vo.chat;

import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;
import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

/**
 * 流式对话的入参 —— {@code POST /chat/completion}。
 *
 * <p><b>为什么用 POST 而不是 GET</b>:GET 的参数长度有上限(各网关还不一样),
 * 用户贴一大段代码或长文时会被截断、直接 414;对话接口天生就是「长文本进」,POST + JSON 才靠谱。
 *
 * <p>⚠️ <b>{@code @Builder.Default} 不能省</b>:Lombok 的 {@code @Builder} 会丢掉字段的初始值
 * (只在 builder 里补默认值),不写 {@code @Builder.Default} 的话,「前端不传 networkSearch」
 * 拿到的就是 {@code null} 而不是 {@code false}。所以下面两个「有默认值」的字段都标了它,
 * 并且各自配一个 null 兜底的读法({@link #networkSearchEnabled()} / {@link #temperatureOrDefault()})——
 * 前端显式传 {@code null} 时也不会炸。
 *
 * <p>校验由控制器上的 {@code @Valid} 触发,失败走 {@code ApiExceptionHandler} → 400。
 */
@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
public class AiChatReqVO {

    /** 温度默认值 —— 前端不传时用它 */
    public static final double DEFAULT_TEMPERATURE = 0.7;

    /**
     * 用户消息。
     */
    @NotBlank(message = "用户消息不能为空")
    @Size(max = 20000, message = "用户消息过长")
    private String message;

    /**
     * 对话 ID —— 同一个 ID 共享上下文记忆,不同 ID 互不干扰。
     *
     * <p>不传 = 落 {@code default}(所有不传 chatId 的请求共用一个会话)。
     */
    private String chatId;

    /**
     * 想要调用的模型名称。
     *
     * <p>取值规则和别处的 {@code ?model=} 一致(见 {@code ChatModelRouter}):provider 名 / 别名 /
     * 数据库模型清单({@code t_ai_model})里的 code / 完整的模型 ID 都认。
     *
     * <p>⚠️ 不传 = 走默认 provider 的默认模型,<b>不是报错</b> —— 前端模型选择器还没接上时,
     * 这个接口照样能用(教程里写的是 {@code @NotBlank},这里放宽成「可空」更贴合本项目的路由规则)。
     */
    private String modelName;

    /**
     * 是否开启联网搜索。
     *
     * <p>⚠️ 只有「provider 配了 {@code web-search}」的模型才支持;不支持的模型传 {@code true}
     * 会直接 400,不会静默降级(静默降级会让用户以为搜过了)。
     */
    @Builder.Default
    private Boolean networkSearch = false;

    /**
     * 温度值(0 ~ 2);不传 = {@link #DEFAULT_TEMPERATURE}。
     */
    @Builder.Default
    private Double temperature = DEFAULT_TEMPERATURE;

    /**
     * 要启用的工具 —— 逗号分隔的短名,{@code all} = 全开,{@code none} = 全关。
     *
     * <p>不传 = 用配置的默认工具({@code app.tools.default-tools});规则和 {@code ?tools=} 完全一样。
     */
    private String tools;

    /**
     * 本次请求是否联网搜索 —— 前端没传这个字段 = 不联网。
     */
    public boolean networkSearchEnabled() {
        return Boolean.TRUE.equals(networkSearch);
    }

    /**
     * 本次请求的温度 —— 前端没传(或者传了 null)= 默认温度。
     */
    public double temperatureOrDefault() {
        return (temperature == null) ? DEFAULT_TEMPERATURE : temperature;
    }
}
