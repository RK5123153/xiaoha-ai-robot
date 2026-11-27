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
 * <p>入口:/scalar(UI)、/v3/api-docs(JSON,给 Apifox / Postman / SDK 生成用)。
 * 不少接口直接返回 {@code String} / {@code Map},spec 只能给粗粒度 schema —— 要精确到字段得先抽 DTO。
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

                                **对话路径**:
                                - `/ai/**`      —— ChatModel 直连,多模型路由(`?model=`),无记忆
                                - `/v2/ai/**`   —— ChatClient + 会话记忆(`?chatId=`),Cassandra 版,重启不丢
                                - `/v3/ai/**`   —— Prompt 说明书(`/v3/ai/prompt` 看结构、`/v3/ai/roles` 看角色)
                                - `/v4/ai/**`   —— 手写版聊天记忆(不依赖 Spring AI 的 ChatMemory),
                                                  内存版、重启即丢;`/v4/ai/chats/{chatId}` 能直接看存了什么
                                - `/v7/ai/**`   —— 提示词模板(`.st` 文件 + 占位符),
                                                  支持自定义占位符定界符(`#!delimiters=<>`)与多角色
                                                  (`#!role=system/user/assistant`);
                                                  `/v7/ai/templates` 看模板清单、`/v7/ai/template` 预览渲染结果
                                - `/v8/ai/**`   —— 结构化输出:模型吐 JSON,直接转成 Bean / Map / List
                                                  (`BeanOutputConverter` / `MapOutputConverter` / `ListOutputConverter`)
                                - `/v9/ai/**`   —— 多模态(看图说话):上传图片 + SSE 流式
                                - `/mcp/ai/**`  —— 带 MCP 工具的对话(默认把所有 MCP 工具打开)
                                - `/chat/**`    —— 会话侧的新接口:`/chat/completion` 对话(SSE)、
                                                  `/chat/list` 会话列表(游标分页)、`/chat/{uuid}/last-turn` 回滚最后一轮
                                - `/customer-service/**` —— AI 客服:知识库问答文件的上传与管理 + 问答(SSE)

                                **流式接口说明**:`/ai/generateStream`、`/v2/ai/generateStream`、
                                `/v3/ai/generateStream`、`/v4/ai/generateStream`、`/v7/ai/generateStream`、
                                `/v9/ai/generateStream`、`/mcp/ai/generateStream`、`/chat/completion`、
                                `/customer-service/chat`
                                返回 SSE(`text/event-stream`),事件名分四种:
                                - `message`  —— 正文分片,data 是 JSON 信封 `{"v":"分片原文"}`
                                - `thinking` —— 思考链分片(可选监听,不监听会被浏览器忽略)
                                - `source`   —— 联网搜索的来源(标题 + 链接),data 是 JSON 数组
                                - `error`    —— 错误说明(模型没吐出正文时补发)

                                ⚠️ `/v12/ai/text2video/stream` 也是 SSE,但**协议刻意不同**:
                                事件名是 `progress` / `result` / `error`,不复用上面那套。

                                在 Scalar UI 里点「Try it」能直接看到 SSE 原始流。
                                """)
                        .contact(new Contact().name("xiaoha-ai-robot")))
                .servers(List.of(
                        new Server().url("http://localhost:8080").description("本地开发")));
    }
}
