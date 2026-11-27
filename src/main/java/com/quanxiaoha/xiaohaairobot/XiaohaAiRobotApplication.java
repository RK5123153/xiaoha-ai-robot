package com.quanxiaoha.xiaohaairobot;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.scheduling.annotation.EnableAsync;
import org.springframework.scheduling.annotation.EnableScheduling;

/**
 * 入口。
 *
 * <p>application.yml 里把 {@code spring.ai.model.*} 全部设成空串,关闭 Spring AI 的 6 个原生 AutoConfiguration;ChatModel 由 {@code ChatModelRegistry} 按 {@code app.models.*} 手动构建。
 *
 * <p>⚠️ {@code @EnableScheduling} 是给「问答文件异步向量化」用的(见 {@code MdVectorizeService#poll})。
 *
 * <p>⚠️ {@code @EnableAsync} 是给「事件订阅者异步执行」用的(见 {@code AiCustomerServiceMdUploadedListener})——
 * 没有它,{@code @Async} 是个哑注解,方法照样跑在发布方(HTTP)线程上,上传接口会被向量化拖住。
 */
@SpringBootApplication
@EnableScheduling
@EnableAsync
public class XiaohaAiRobotApplication {

    public static void main(String[] args) {
        SpringApplication.run(XiaohaAiRobotApplication.class, args);
    }
}
