package com.quanxiaoha.xiaohaairobot.config;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/**
 * 聊天记忆 (ChatMemory) 配置 —— 跨请求保留上下文。
 *
 * <p>Spring AI 把"记忆"拆成两层抽象:
 * <ul>
 *   <li>{@link org.springframework.ai.chat.memory.ChatMemoryRepository} ── 存储层(消息怎么落盘)
 *       本项目用 {@link FileChatMemoryRepository},每个 chatId 一个 JSON 文件,服务重启不丢</li>
 *   <li>{@link org.springframework.ai.chat.memory.ChatMemory} ── 语义层(消息怎么读/写)。
 *       这里用 MessageWindowChatMemory 滑动窗口策略,超过 maxMessages 自动丢最老的(避免塞满 LLM 的上下文)</li>
 * </ul>
 *
 * <p>本 bean 接下来会被 {@link org.springframework.ai.chat.client.advisor.MessageChatMemoryAdvisor}
 * 注入。Advisor 每次自动从历史里取消息拼进 prompt,业务代码不用手工管。
 */
@Configuration
public class ChatMemoryConfig {

    /**
     * 文件版 ChatMemoryRepository —— 替换 Spring Boot 默认提供的 InMemoryChatMemoryRepository。
     *
     * <p>Spring AI 的 {@code ChatMemoryRepositoryAutoConfiguration} 上有
     * {@code @ConditionalOnMissingBean},所以这个 @Bean 注册后,InMemory 的就不会再被装配。
     *
     * <p>想换 Redis/MySQL:实现一个 {@code ChatMemoryRepository} 接口的类,自己 @Bean 即可。
     */
    @Bean
    public FileChatMemoryRepository fileChatMemoryRepository(
            @Value("${app.chat-memory.storage-path:./data/chat-memory}") String storagePath) {
        return new FileChatMemoryRepository(storagePath);
    }

    /**
     * 把 ChatMemoryRepository 包装成有"滑动窗口"语义的 ChatMemory。
     */
    @Bean
    public org.springframework.ai.chat.memory.ChatMemory chatMemory(
            FileChatMemoryRepository repository) {
        return org.springframework.ai.chat.memory.MessageWindowChatMemory.builder()
                .maxMessages(50) // 滑动窗口最多保留 50 条消息(用户 + 助手算 2 条 → 约 25 轮对话)
                .chatMemoryRepository(repository)
                .build();
    }
}
