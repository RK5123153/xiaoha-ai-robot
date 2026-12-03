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
 * 聊天记忆 (ChatMemory) 配置 —— 持久化到 Cassandra,滑动窗口保留最近 N 条消息。
 *
 * <p>⚠️ 注入具体类 {@link CassandraChatMemoryRepository} 而不是接口:Cassandra 没配好时自动装配会静默退回
 * {@code InMemoryChatMemoryRepository}(服务照常启动,但重启一次记忆全丢),注入具体类能让它启动就失败。
 */
@Configuration
public class ChatMemoryConfig {

    private static final Logger log = LoggerFactory.getLogger(ChatMemoryConfig.class);

    /**
     * 把 ChatMemoryRepository 包装成有"滑动窗口"语义的 ChatMemory。
     *
     * @param repository  聊天记忆仓库(必须是 Cassandra 实现,注入具体类才能启动就失败)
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
