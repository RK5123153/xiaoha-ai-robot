package com.quanxiaoha.xiaohaairobot;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;

/**
 * 入口。
 *
 * <p>application.yml 里把 {@code spring.ai.model.*} 全部设成空串,关闭 Spring AI 的 6 个原生 AutoConfiguration;ChatModel 由 {@code ChatModelRegistry} 按 {@code app.models.*} 手动构建。
 */
@SpringBootApplication
public class XiaohaAiRobotApplication {

    public static void main(String[] args) {
        SpringApplication.run(XiaohaAiRobotApplication.class, args);
    }
}
