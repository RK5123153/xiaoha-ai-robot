package com.quanxiaoha.xiaohaairobot;

import org.junit.jupiter.api.Test;

/**
 * 占位测试类。
 *
 * 默认 Spring Initializr 生成的 {@code @SpringBootTest contextLoads()} 在本项目里**故意禁用**：
 * 它会启动整个 Spring 上下文，触发 Spring AI 的 AnthropicChatModel 初始化，
 * 进而真的去连一次 MiniMax API，会消耗 token 配额。
 *
 * 真要写测试建议两条路：
 *   - @WebMvcTest + @MockBean AnthropicChatModel，只测 web 层
 *   - 用 WireMock / MockWebServer 拦截 api.minimaxi.com 让 context 起得来
 *
 * 等需要的时候再启用。
 */
class XiaohaAiRobotApplicationTests {

    @Test
    void placeholder() {
        // 见类注释，等补 mock 后再启用真正的 contextLoads()
    }
}
