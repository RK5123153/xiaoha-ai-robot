package com.quanxiaoha.xiaohaairobot.config;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.ai.chat.memory.ChatMemoryRepository;
import org.springframework.ai.chat.messages.Message;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.util.List;

/**
 * 一次性迁移:把旧版「文件版记忆」搬进 Cassandra(启动后调一次 {@code POST /admin/chats/migrate-from-files})。
 *
 * <p>⚠️ 只做加不做删、目标端已有会话跳过不覆盖(可重复调用);旧文件把 chatId 里的非字母数字字符换成了
 * {@code _},迁移后的 ID 是「净化后」的版本,和前端当前持有的可能对不上(UUID 形式不受影响)。
 */
@Component
public class ChatMemoryMigration {

    private static final Logger log = LoggerFactory.getLogger(ChatMemoryMigration.class);

    private final ChatMemoryRepository repository;

    /** 旧版文件仓库 —— 只作为「读」用,不注册成 bean(免得和 Cassandra 仓库抢类型) */
    private final FileChatMemoryRepository legacy;

    public ChatMemoryMigration(ChatMemoryRepository repository,
                               @Value("${app.chat-memory.storage-path:./data/chat-memory}") String legacyPath) {
        this.repository = repository;
        this.legacy = new FileChatMemoryRepository(legacyPath);
    }

    /**
     * 执行迁移。
     *
     * @return 迁移结果统计
     */
    public MigrationResult migrate() {
        List<String> chatIds = legacy.findConversationIds();
        int migrated = 0;
        int skipped = 0;
        int empty = 0;

        for (String chatId : chatIds) {
            List<Message> messages = legacy.findByConversationId(chatId);
            if (messages.isEmpty()) {
                empty++;
                continue;
            }
            if (!repository.findByConversationId(chatId).isEmpty()) {
                skipped++;
                continue;
            }
            repository.saveAll(chatId, messages);
            migrated++;
        }

        log.info("[migration] 文件记忆 → Cassandra:共 {} 个会话,迁移 {} 个,跳过(已存在) {} 个,跳过(空/损坏) {} 个",
                chatIds.size(), migrated, skipped, empty);
        return new MigrationResult(chatIds.size(), migrated, skipped, empty);
    }

    /**
     * 迁移结果统计。
     *
     * @param total   旧目录里的会话总数
     * @param migrated 实际迁移进 Cassandra 的数量
     * @param skipped 因为目标端已有数据而跳过的数量
     * @param empty   空文件 / 解析失败而跳过的数量
     */
    public record MigrationResult(int total, int migrated, int skipped, int empty) {
    }
}
