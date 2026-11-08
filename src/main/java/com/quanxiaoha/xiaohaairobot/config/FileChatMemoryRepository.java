package com.quanxiaoha.xiaohaairobot.config;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.ai.chat.memory.ChatMemoryRepository;
import org.springframework.ai.chat.messages.AbstractMessage;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.messages.Message;
import org.springframework.ai.chat.messages.SystemMessage;
import org.springframework.ai.chat.messages.UserMessage;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.Stream;

/**
 * 文件版 {@link ChatMemoryRepository} —— 把多轮对话持久化到磁盘,服务重启不丢。
 *
 * <p>每个 chatId 一个文件: <code>{chatId}.json</code>
 * 文件内容是 JSON 数组,每条形如 <code>{"type":"user|assistant|system","content":"..."}</code>。
 * 重启时全量 list 即可,运行期所有 saveAll 同步落盘(简单稳,代价是 IO 频繁,生产可换异步 + 批量)。
 *
 * <p>线程安全:所有读写共用一个 lock 对象,避免并发写冲突;
 * 单文件粒度也小,锁竞争影响忽略。
 */
public class FileChatMemoryRepository implements ChatMemoryRepository {

    private final Path storageDir;
    private final ObjectMapper mapper = new ObjectMapper();
    private final Object lock = new Object();

    public FileChatMemoryRepository(String storagePath) {
        this.storageDir = Paths.get(storagePath);
        try {
            Files.createDirectories(storageDir);
        } catch (IOException e) {
            throw new IllegalStateException("Cannot create chat memory storage dir: " + storagePath, e);
        }
    }

    @Override
    public List<String> findConversationIds() {
        if (!Files.isDirectory(storageDir)) return List.of();
        try (Stream<Path> stream = Files.list(storageDir)) {
            return stream
                    .filter(p -> p.toString().endsWith(".json"))
                    .map(p -> p.getFileName().toString().replace(".json", ""))
                    .sorted()
                    .toList();
        } catch (IOException e) {
            return List.of();
        }
    }

    @Override
    public List<Message> findByConversationId(String conversationId) {
        Path file = storageDir.resolve(safeName(conversationId) + ".json");
        if (!Files.exists(file)) return List.of();
        synchronized (lock) {
            try {
                String json = Files.readString(file, StandardCharsets.UTF_8);
                // 把 TypeReference 拆成两行,匿名类上的 diamond 在某些 IDE 会推断不出
                TypeReference<List<Map<String, String>>> typeRef = new TypeReference<>() {};
                List<Map<String, String>> rawList = mapper.readValue(json, typeRef);
                List<Message> out = new ArrayList<>(rawList.size());
                for (Map<String, String> m : rawList) {
                    out.add(toMessage(m));
                }
                return out;
            } catch (IOException e) {
                return List.of();
            }
        }
    }

    @Override
    public void saveAll(String conversationId, List<Message> messages) {
        Path file = storageDir.resolve(safeName(conversationId) + ".json");
        List<Map<String, String>> rawList = new ArrayList<>(messages.size());
        for (Message m : messages) {
            Map<String, String> entry = new LinkedHashMap<>();
            entry.put("type", typeOf(m));
            // Message interface 没有 getContent()/getText(),真实取文本的 API 是
            // AbstractMessage.getText(),所有 Message 实现类都继承它 —— 这里强转一下。
            entry.put("content", ((AbstractMessage) m).getText());
            rawList.add(entry);
        }
        synchronized (lock) {
            try {
                String json = mapper.writeValueAsString(rawList);
                // 用 Files.write(byte[]) 替代 Files.writeString —— 后者在某些 overload 组合下 IDE 解析歧义
                Files.write(file, json.getBytes(StandardCharsets.UTF_8));
            } catch (IOException e) {
                throw new RuntimeException("Failed to write memory: " + file, e);
            }
        }
    }

    @Override
    public void deleteByConversationId(String conversationId) {
        Path file = storageDir.resolve(safeName(conversationId) + ".json");
        synchronized (lock) {
            try {
                Files.deleteIfExists(file);
            } catch (IOException e) {
                // 删不到就删不到,不影响主流程
            }
        }
    }

    /** 防止 chatId 包含 / 等特殊字符逃出 storageDir */
    private static String safeName(String chatId) {
        return chatId.replaceAll("[^a-zA-Z0-9_\\-]", "_");
    }

    private static String typeOf(Message m) {
        if (m instanceof UserMessage) return "user";
        if (m instanceof AssistantMessage) return "assistant";
        if (m instanceof SystemMessage) return "system";
        return "unknown";
    }

    private static Message toMessage(Map<String, String> map) {
        String type = map.get("type");
        String content = map.getOrDefault("content", "");
        return switch (type == null ? "" : type) {
            case "user" -> new UserMessage(content);
            case "assistant" -> new AssistantMessage(content);
            case "system" -> new SystemMessage(content);
            default -> throw new IllegalArgumentException("Unknown message type: " + type);
        };
    }
}
