package com.quanxiaoha.xiaohaairobot;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.scheduling.annotation.EnableScheduling;

/**
 * 入口。
 *
 * <p>application.yml 里把 {@code spring.ai.model.*} 全部设成空串,关闭 Spring AI 的 6 个原生 AutoConfiguration;ChatModel 由 {@code ChatModelRegistry} 按 {@code app.models.*} 手动构建。
 *
 * <p>⚠️ {@code @EnableScheduling} 是给「问答文件异步向量化」用的(见 {@code MdVectorizeService#poll})。
 */
@SpringBootApplication
@EnableScheduling
public class XiaohaAiRobotApplication {

    public static void main(String[] args) {
        SpringApplication.run(XiaohaAiRobotApplication.class, args);
    }
}
