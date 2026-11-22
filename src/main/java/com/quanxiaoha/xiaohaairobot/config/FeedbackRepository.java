package com.quanxiaoha.xiaohaairobot.config;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.quanxiaoha.xiaohaairobot.support.JsonSupport;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.StandardOpenOption;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/**
 * 用户反馈(点赞/点踩)的存储 —— 追加写的 JSONL 文件(一行一个 JSON 对象)。
 *
 * <p>用的 Jackson 2({@code com.fasterxml.jackson})与项目其他落盘代码一致:classpath 上 Jackson 2 / 3 都在,
 * 自己 new 一个不受 Spring 自动配置影响;所有写操作共用一把锁,避免并发写导致行内容交叉。
 */
@Component
public class FeedbackRepository {

    private final Path file;
    /** 共享的 Jackson 2 mapper(见 JsonSupport) */
    private final ObjectMapper mapper = JsonSupport.mapper();
    private final Object lock = new Object();

    public FeedbackRepository(
            @Value("${app.feedback.storage-path:./data/feedback/feedback.jsonl}") String path) {
        this.file = Paths.get(path);
        Path parent = this.file.getParent();
        if (parent != null) {
            try {
                Files.createDirectories(parent);
            } catch (IOException e) {
                throw new IllegalStateException("Cannot create feedback storage dir: " + parent, e);
            }
        }
    }

    /**
     * 追加一条反馈。
     *
     * @param chatId    会话 ID
     * @param turnIndex 第几轮的回答(从 1 开始)
     * @param rating    up | down
     */
    public void append(String chatId, int turnIndex, String rating) {
        Map<String, Object> entry = new LinkedHashMap<>();
        entry.put("chatId", chatId);
        entry.put("turnIndex", turnIndex);
        entry.put("rating", rating);
        entry.put("createdAt", Instant.now().toString());
        synchronized (lock) {
            try {
                // ⚠️ 写之前确保目录还在:目录被清理脚本删掉后每次写都会 NoSuchFileException,
                //    且目录不会自己长回来,只能重启服务。
                Path parent = file.getParent();
                if (parent != null) {
                    Files.createDirectories(parent);
                }
                String line = mapper.writeValueAsString(entry);
                // 用 "\n" 而不是 System.lineSeparator():JSONL 固定用 LF 才能在任何平台上被同一套工具读
                Files.write(file, (line + "\n").getBytes(StandardCharsets.UTF_8),
                        StandardOpenOption.CREATE, StandardOpenOption.APPEND);
            } catch (IOException e) {
                throw new RuntimeException("Failed to append feedback: " + file, e);
            }
        }
    }

    /**
     * 读出全部反馈(测试/查看用);某一行解析失败就跳过那一行,坏数据不该让整个接口挂掉。
     */
    public List<Map<String, Object>> findAll() {
        if (!Files.exists(file)) return List.of();
        synchronized (lock) {
            try {
                TypeReference<Map<String, Object>> typeRef = new TypeReference<>() {};
                return Files.readAllLines(file, StandardCharsets.UTF_8).stream()
                        .filter(line -> !line.isBlank())
                        .map(line -> {
                            try {
                                return mapper.readValue(line, typeRef);
                            } catch (IOException e) {
                                return null;
                            }
                        })
                        .filter(Objects::nonNull)
                        .toList();
            } catch (IOException e) {
                return List.of();
            }
        }
    }
}
