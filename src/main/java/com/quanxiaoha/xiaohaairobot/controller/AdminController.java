package com.quanxiaoha.xiaohaairobot.controller;

import com.quanxiaoha.xiaohaairobot.config.ChatMemoryMigration;
import com.quanxiaoha.xiaohaairobot.config.ChatMemoryOperations;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.annotation.Resource;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 管理类端点 —— dev/ops 用,不暴露给前端。
 *
 * <p>生产环境务必加认证(Spring Security + API key 之类),这里因为是本地 dev 演示,先开放着。
 */
@RestController
@RequestMapping("/admin")
@Tag(name = "管理 · 内部运维", description = "/admin/** —— dev/ops 专用,生产环境务必加鉴权")
public class AdminController {

    /** 聊天记忆操作层(底层是 Cassandra) */
    @Resource
    private ChatMemoryOperations memoryOps;

    /** 旧版文件记忆 → Cassandra 的一次性迁移 */
    @Resource
    private ChatMemoryMigration migration;

    /**
     * 列出所有对话 ID —— 看 Cassandra 里有哪些会话分区
     */
    @GetMapping("/chats")
    public List<String> listChats() {
        return memoryOps.findConversationIds();
    }

    /**
     * 清空某 chatId 的全部历史
     */
    @DeleteMapping("/chats/{chatId}")
    public Map<String, Object> clearChat(@PathVariable String chatId) {
        int before = memoryOps.findByConversationId(chatId).size();
        memoryOps.deleteByConversationId(chatId);
        return Map.of("chatId", chatId, "deletedMessages", before);
    }

    /**
     * 看某个 chatId 的<b>记忆窗口</b> —— 模型这一轮实际看到的上下文。
     *
     * <p>和 {@code GET /v2/ai/chats/{uuid}} 的区别:那个返回 PostgreSQL 里的<b>完整归档</b>
     * (全量历史,给人看);这个返回<b>滑动窗口里最近的那些消息</b>(模型真正吃进去的部分)。
     * 「记忆有没有生效」「为什么模型像不记得上一句」,看这个接口最直接。
     */
    @GetMapping("/chats/{chatId}/memory")
    public Map<String, Object> viewMemory(@PathVariable String chatId) {
        List<Map<String, Object>> messages = memoryOps.viewByConversationId(chatId);
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("chatId", chatId);
        result.put("messageCount", messages.size());
        result.put("messages", messages);
        return result;
    }

    /**
     * 清空所有对话(慎用)
     *
     * <p>⚠️ Cassandra 版是「逻辑删除」:每个会话写一行空消息,旧行还留在表里,
     * 靠 TTL(default_time_to_live)过期回收 —— 不是真的 DELETE 行。
     */
    @DeleteMapping("/chats")
    public Map<String, Object> clearAll() {
        List<String> all = memoryOps.findConversationIds();
        for (String id : all) {
            memoryOps.deleteByConversationId(id);
        }
        return Map.of("deletedChats", all.size());
    }

    /**
     * 把旧版「文件记忆」迁移进 Cassandra(一次性)。
     *
     * <p>旧数据在 {@code ./data/chat-memory/*.json};只做加法,目标端已有的会话跳过 —— 可以重复调用。
     */
    @PostMapping("/chats/migrate-from-files")
    public Map<String, Object> migrateFromFiles() {
        ChatMemoryMigration.MigrationResult result = migration.migrate();
        return Map.of(
                "total", result.total(),
                "migrated", result.migrated(),
                "skipped", result.skipped(),
                "empty", result.empty());
    }
}
