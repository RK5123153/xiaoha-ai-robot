package com.quanxiaoha.xiaohaairobot.tools;

/**
 * 「可被大模型调用的工具」的标记接口 —— 项目里所有 Tool 都实现它。
 *
 * <p><b>为什么要有这个接口</b>(而不是在控制器里写死 {@code .tools(new DateTimeTools(), new WeatherTools())}):
 * <ul>
 *   <li>写死的话,每加一个工具就要改控制器 —— 改一个类、漏一个接口,很容易出事</li>
 *   <li>有了它,<b>加工具 = 加一个 {@code @Component} 实现本接口</b>,
 *       {@link ToolRegistry} 启动时自动收集,URL 参数 {@code ?tools=} 直接就能用上,
 *       Java 侧一行都不用改(和本项目「加 alias 不用改 Java」的思路一致)</li>
 * </ul>
 *
 * <p><b>注意和 Spring AI 的 {@code @Tool} 注解不是一回事</b>:
 * <ul>
 *   <li>{@code @Tool}(org.springframework.ai.tool.annotation.Tool)—— 标在<b>方法</b>上,
 *       告诉 Spring AI「这个方法可以给模型用」,并提供模型能看懂的描述和参数 Schema</li>
 *   <li>{@link AiTool}(本接口)—— 标在<b>类</b>上,给本项目的工具注册表一个「统一的身份」,
 *       用来生成 URL 参数里的短名和给人看的说明</li>
 * </ul>
 */
public interface AiTool {

    /**
     * 工具的短名 —— URL 参数 {@code ?tools=xxx} 里用的就是它。
     *
     * <p>约定用小写短横线(如 {@code datetime} / {@code weather}),别用中文或驼峰:
     * 这个名字会直接出现在请求 URL 里。
     */
    String toolName();

    /**
     * 工具说明 —— 给人看的(接口 {@code /v2/ai/tools} 会把它列出来)。
     *
     * <p>⚠️ <b>注意和 {@code @Tool(description = ...)} 的区别</b>:
     * 模型读的是方法上的 {@code @Tool(description)},这里的描述只是给人看的;
     * 两者都要写 —— 前者决定「模型会不会调用它」,后者决定「调用方知不知道它能干什么」。
     */
    String toolDescription();

    /**
     * 工具的中文短名 —— 给前端做按钮标签用(比如「日期时间」「高德地图」)。
     *
     * <p>为什么不让前端自己映射:前端一旦写死名字映射,后端加个工具就得改前端;
     * 由后端自己报,前端只负责显示,后端加工具前端零改动。
     */
    String toolLabel();
}
