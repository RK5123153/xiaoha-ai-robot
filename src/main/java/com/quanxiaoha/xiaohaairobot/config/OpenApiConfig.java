package com.quanxiaoha.xiaohaairobot.config;

import io.swagger.v3.oas.models.OpenAPI;
import io.swagger.v3.oas.models.info.Contact;
import io.swagger.v3.oas.models.info.Info;
import io.swagger.v3.oas.models.servers.Server;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import java.util.List;

/**
 * OpenAPI(Swagger 3.1)文档的全局元信息 —— 由 springdoc 自动扫描 {@code @RestController} 生成。
 *
 * <p>两个入口:
 * <ul>
 *   <li>{@code http://localhost:8080/scalar}          —— Scalar UI(人看的,左侧分组 + 右侧「Try it」直接发请求)</li>
 *   <li>{@code http://localhost:8080/v3/api-docs}      —— OpenAPI JSON(机器读的:
 *       Apifox / Postman / openapi-generator / 前端 SDK 生成 都吃这个)</li>
 * </ul>
 *
 * <p><b>只想看接口清单,不想启动服务</b>:用 springdoc 的 maven 插件在构建期生成静态文档
 * ({@code org.springdoc:springdoc-openapi-maven-plugin}),产物是纯 html/md,能进 git 当接口契约。
 *
 * <p><b>关于返回类型</b>:本项目不少接口直接返回 {@code String} / {@code Map<String,Object>}
 * (见 ChatController / AdminController),所以 spec 里的 response schema 只能给出
 * 「string」「object」这种粗粒度描述 —— 这是代码本身没给 DTO 造成的,不是文档工具的问题。
 * 想让文档精确到字段,得先把这些接口的入参/出参抽成 record(DTO),再补 {@code @Schema}。
 */
@Configuration
public class OpenApiConfig {

    @Bean
    public OpenAPI xiaohaOpenApi() {
        return new OpenAPI()
                .info(new Info()
                        .title("小哈 AI 机器人 API")
                        .version("v1")
                        .description("""
                                多模型对话 / 会话记忆 / 提示词角色 / 反馈上报 的 HTTP 接口。

                                **六条对话路径**:
                                - `/ai/**`      —— ChatModel 直连,多模型路由(`?model=`),无记忆
                                - `/v2/ai/**`   —— ChatClient + 会话记忆(`?chatId=`),落盘版,重启不丢
                                - `/v3/ai/**`   —— Prompt 说明书(`/v3/ai/prompt` 看结构、`/v3/ai/roles` 看角色)
                                - `/v4/ai/**`   —— 手写版聊天记忆(不依赖 Spring AI 的 ChatMemory),
                                                  内存版、重启即丢;`/v4/ai/chats/{chatId}` 能直接看存了什么
                                - `/v7/ai/**`   —— 提示词模板(`.st` 文件 + 占位符),
                                                  支持自定义占位符定界符(`#!delimiters=<>`)与多角色
                                                  (`#!role=system/user/assistant`);
                                                  `/v7/ai/templates` 看模板清单、`/v7/ai/template` 预览渲染结果
                                - `/v8/ai/**`   —— 结构化输出:模型吐 JSON,直接转成 Bean / Map / List
                                                  (`BeanOutputConverter` / `MapOutputConverter` / `ListOutputConverter`)

                                **流式接口说明**:`/ai/generateStream`、`/v2/ai/generateStream`、
                                `/v3/ai/generateStream`、`/v4/ai/generateStream`、`/v7/ai/generateStream`
                                返回 SSE(`text/event-stream`),事件名分三种:
                                - `message`  —— 正文分片,data 是 JSON 信封 `{"v":"分片原文"}`
                                - `thinking` —— 思考链分片(可选监听,不监听会被浏览器忽略)
                                - `error`    —— 错误说明(模型没吐出正文时补发)

                                在 Scalar UI 里点「Try it」能直接看到 SSE 原始流。
                                """)
                        .contact(new Contact().name("xiaoha-ai-robot")))
                .servers(List.of(
                        new Server().url("http://localhost:8080").description("本地开发")));
    }
}
