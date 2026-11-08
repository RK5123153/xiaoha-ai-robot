package com.quanxiaoha.xiaohaairobot;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;

/**
 * 入口。
 *
 * 关闭 Spring AI 自动装配:在 application.yml 中把 spring.ai.model.* 全部设成空串,
 * 6 个原生 AutoConfiguration(chat / embedding / image / audio speech /
 * audio transcription / moderation)全部不激活。我们用自己的 ChatModelRegistry
 * 按 app.models.* 手动 build ChatModel,加新模型只需:
 *   1. yml 加一段 provider 配置
 *   2. Java 在 ChatModelRegistry.buildChatModel / ChatController.buildCallOptions
 *      各加一个 case
 */
@SpringBootApplication
public class XiaohaAiRobotApplication {

    public static void main(String[] args) {
        SpringApplication.run(XiaohaAiRobotApplication.class, args);
    }
}
