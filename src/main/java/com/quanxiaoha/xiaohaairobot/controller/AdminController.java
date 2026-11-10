package com.quanxiaoha.xiaohaairobot.controller;

import com.quanxiaoha.xiaohaairobot.config.FileChatMemoryRepository;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.annotation.Resource;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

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

    @Resource
    private FileChatMemoryRepository repository;

    /**
     * 列出所有对话 ID —— 看 ./data/chat-memory 下有哪些 .json 文件
     */
    @GetMapping("/chats")
    public List<String> listChats() {
        return repository.findConversationIds();
    }

    /**
     * 清空某 chatId 的全部历史
     */
    @DeleteMapping("/chats/{chatId}")
    public Map<String, Object> clearChat(@PathVariable String chatId) {
        int before = repository.findByConversationId(chatId).size();
        repository.deleteByConversationId(chatId);
        return Map.of("chatId", chatId, "deletedMessages", before);
    }

    /**
     * 清空所有对话(慎用) —— 删 storage 目录下所有 .json
     */
    @DeleteMapping("/chats")
    public Map<String, Object> clearAll() {
        List<String> all = repository.findConversationIds();
        for (String id : all) {
            repository.deleteByConversationId(id);
        }
        return Map.of("deletedChats", all.size());
    }
}
