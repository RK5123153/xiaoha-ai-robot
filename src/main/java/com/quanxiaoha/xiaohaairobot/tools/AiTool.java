package com.quanxiaoha.xiaohaairobot.tools;

/**
 * 「可被大模型调用的工具」的标记接口 —— 项目里所有 Tool 都实现它,{@link ToolRegistry} 启动时自动收集。
 *
 * <p>与 Spring AI 的 {@code @Tool} 注解不是一回事:注解标在方法上给模型用,本接口标在类上,只用于生成短名与说明。
 */
public interface AiTool {

    /**
     * 工具的短名 —— URL 参数 {@code ?tools=xxx} 里用的就是它,约定用小写短横线(如 {@code datetime})。
     */
    String toolName();

    /**
     * 工具说明 —— 给人看的(接口 {@code /v2/ai/tools} 会把它列出来)。
     *
     * <p>⚠️ 注意和 {@code @Tool(description = ...)} 的区别:模型读的是方法上的 {@code @Tool(description)},这里只给人看。
     */
    String toolDescription();

    /**
     * 工具的中文短名 —— 给前端做按钮标签用(比如「日期时间」「高德地图」)。
     *
     * <p>由后端自己报,前端只负责显示,后端加工具前端零改动。
     */
    String toolLabel();
}
