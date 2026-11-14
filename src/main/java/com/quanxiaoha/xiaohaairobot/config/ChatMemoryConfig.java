package com.quanxiaoha.xiaohaairobot.config;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.ai.chat.memory.ChatMemory;
import org.springframework.ai.chat.memory.MessageWindowChatMemory;
import org.springframework.ai.chat.memory.repository.cassandra.CassandraChatMemoryRepository;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/**
 * 聊天记忆 (ChatMemory) 配置 —— 跨请求保留上下文,<b>持久化到 Cassandra</b>。
 *
 * <p>Spring AI 把"记忆"拆成两层抽象:
 * <ul>
 *   <li>{@link org.springframework.ai.chat.memory.ChatMemoryRepository} ── 存储层(消息怎么落盘)
 *       本项目用 Spring AI 自带的 {@link CassandraChatMemoryRepository}:
 *       每个 chatId 一个分区,重启不丢,多实例共享同一份记忆</li>
 *   <li>{@link org.springframework.ai.chat.memory.ChatMemory} ── 语义层(消息怎么读/写)。
 *       这里用 MessageWindowChatMemory 滑动窗口策略,超过 maxMessages 自动丢最老的
 *       (避免塞满 LLM 的上下文)</li>
 * </ul>
 *
 * <p>本 bean 会被 {@code ChatClientController} 注入 —— 记忆的读写由它显式管理
 * (只回写正文,不把思考链写进去),不挂 {@code MessageChatMemoryAdvisor}。
 *
 * <p><b>存储层是 Spring AI 自动装配的</b>:加上
 * {@code spring-ai-starter-model-chat-memory-repository-cassandra} 依赖后,
 * {@code CassandraChatMemoryRepositoryAutoConfiguration} 会根据
 * {@code spring.cassandra.*} + {@code spring.ai.chat.memory.repository.cassandra.*}
 * 建好 {@link CassandraChatMemoryRepository} 这个 bean(顺带把键空间/表/UDT 建出来)。
 * 本类<b>不用</b>再声明它 —— 重复声明反而会和自动装配打架。
 *
 * <p><b>为什么这里注入的是具体类 {@link CassandraChatMemoryRepository} 而不是接口
 * {@code ChatMemoryRepository}</b>:
 * 万一 Cassandra 没配好(没装驱动/连不上节点),自动装配不会产出这个 bean,
 * 而 Spring AI 自带的 {@code ChatMemoryAutoConfiguration} 会"贴心地"退回到
 * {@code InMemoryChatMemoryRepository} —— 服务照常启动,但重启一次记忆全丢,
 * 而且日志里一句提示都没有。注入具体类能让这种情况<b>启动就失败</b>(fail fast),
 * 而不是悄悄降级成内存存储。
 */
@Configuration
public class ChatMemoryConfig {

    private static final Logger log = LoggerFactory.getLogger(ChatMemoryConfig.class);

    /**
     * 把 ChatMemoryRepository 包装成有"滑动窗口"语义的 ChatMemory。
     *
     * @param repository Cassandra 版仓库(Spring AI 自动装配)
     * @param maxMessages 滑动窗口最多保留多少条消息(用户 + 助手算 2 条 → 50 条 ≈ 25 轮)
     */
    @Bean
    public ChatMemory chatMemory(CassandraChatMemoryRepository repository,
                                 @Value("${app.chat-memory.max-messages:50}") int maxMessages) {
        log.info("[memory] 聊天记忆后端 = Cassandra,滑动窗口 = {} 条消息", maxMessages);
        return MessageWindowChatMemory.builder()
                .maxMessages(maxMessages)
                .chatMemoryRepository(repository)
                .build();
    }
}
