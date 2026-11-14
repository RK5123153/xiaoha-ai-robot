package com.quanxiaoha.xiaohaairobot.config;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.ai.chat.memory.ChatMemoryRepository;
import org.springframework.ai.chat.messages.Message;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.util.List;

/**
 * 一次性迁移:把旧版「文件版记忆」搬进 Cassandra。
 *
 * <p><b>为什么需要它</b>:切到 Cassandra 之前,聊天记录是每个 chatId 一个 JSON 文件
 * ({@code ./data/chat-memory/xxx.json})。换了存储后端,前端「刷新页面恢复对话」
 * 会发现老会话全空了 —— 数据没丢,只是躺在没人看的文件里。
 * 这个类把那些文件读出来写进 Cassandra,老会话就回来了。
 *
 * <p><b>怎么用</b>:启动服务后调一次
 * <pre>POST /admin/chats/migrate-from-files</pre>
 *
 * <p><b>安全性</b>:
 * <ul>
 *   <li>只做「加」,不做「删」—— 迁移完文件还在,不满意可以自己处理</li>
 *   <li>目标端已有的会话<b>跳过不覆盖</b> —— 防止把 Cassandra 里更新的对话
 *       用旧文件覆盖回去(所以这个接口可以重复调用,幂等)</li>
 *   <li>空文件 / 坏文件跳过,不中断整批迁移</li>
 * </ul>
 *
 * <p>⚠️ 会话 ID 的一个小坑:旧文件把 chatId 里的非字母数字字符换成了 {@code _},
 * 所以 chatId 本身带特殊字符时,迁移过去的 ID 是「净化后」的版本,和前端当前持有的
 * 那个可能对不上。UUID 形式的 chatId(前端默认生成的)不受影响。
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
                empty++; // 空文件 / 坏文件
                continue;
            }
            if (!repository.findByConversationId(chatId).isEmpty()) {
                skipped++; // 目标端已有数据,不覆盖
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
