package com.quanxiaoha.xiaohaairobot.config;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.quanxiaoha.xiaohaairobot.support.JsonSupport;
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
 * 文件版 {@link ChatMemoryRepository} —— <b>旧版实现,现已不再作为存储后端</b>。
 *
 * <p><b>现状</b>:聊天记忆已经改用 Cassandra(见 {@link ChatMemoryConfig}),
 * 本类现在只作为<b>一次性迁移的数据源</b>被 {@link ChatMemoryMigration} 使用:
 * 把 {@code ./data/chat-memory/*.json} 里的老会话读出来,写进 Cassandra。
 * 迁移完这个目录就可以删了 —— 它<b>不是</b> bean,新的对话不会再落到文件里。
 *
 * <p>格式说明(迁移要读它,所以留着):
 * 每个 chatId 一个文件 <code>{chatId}.json</code>,
 * 内容是 JSON 数组,每条形如 <code>{"type":"user|assistant|system","content":"..."}</code>。
 *
 * <p>线程安全:所有读写共用一个 lock 对象,避免并发写冲突;
 * 单文件粒度也小,锁竞争影响忽略。
 */
public class FileChatMemoryRepository implements ChatMemoryRepository {

    private final Path storageDir;
    /** 共享的 Jackson 2 mapper(见 JsonSupport) */
    private final ObjectMapper mapper = JsonSupport.mapper();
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

    /**
     * 回滚最后一轮对话(删掉最后一条 assistant 和它前面那条 user)。
     *
     * <p>用途:前端的「重新生成」按钮 —— 重新生成前必须先把上一版问答从记忆里去掉,
     * 否则模型会带着上一版答案重答(变成改写而不是重答),而且每点一次记忆文件就多脏一轮。
     *
     * <p>实现说明:直接操作文件即可 —— Spring AI 2.0 的 MessageWindowChatMemory
     * 没有内存缓存({@code get}/{@code add} 都是直接读写 repository),
     * 不存在缓存与文件不一致的问题。
     *
     * @param conversationId 对话 ID
     * @return 被删掉的消息条数(0 = 本来就没有可删的)
     */
    public int deleteLastTurn(String conversationId) {
        Path file = storageDir.resolve(safeName(conversationId) + ".json");
        synchronized (lock) {
            try {
                if (!Files.exists(file)) return 0;
                String json = Files.readString(file, StandardCharsets.UTF_8);
                TypeReference<List<Map<String, String>>> typeRef = new TypeReference<>() {};
                List<Map<String, String>> rawList = mapper.readValue(json, typeRef);
                if (rawList.isEmpty()) return 0;

                // 从尾部往前找:最后一条 assistant,以及它前面那条 user。
                // 正常结构是 [u1,a1,u2,a2,…],所以要删的是最后两条;
                // 但如果最后一条不是 assistant(比如上一轮流被中断,只存了 user),
                // 就只删那一条 user —— 宁可少删,不能把更早的对话删掉。
                int end = rawList.size();
                if ("assistant".equals(rawList.get(end - 1).get("type"))) {
                    end = end - 1; // 删 assistant
                    if (end > 0 && "user".equals(rawList.get(end - 1).get("type"))) {
                        end = end - 1; // 再删它前面的 user
                    }
                } else {
                    end = end - 1; // 最后一条不是 assistant,只删它自己
                }

                // kept 可以是空列表(比如文件里只剩一条被中断的 user):
                // 这时应该把它删掉 —— 否则「重新生成」重发同一个提问后,
                // 记忆里会同时留着上一轮那条没答完的提问,模型会看到重复的问题。
                List<Map<String, String>> kept = rawList.subList(0, end);
                Files.write(file, mapper.writeValueAsString(kept).getBytes(StandardCharsets.UTF_8));
                return rawList.size() - kept.size();
            } catch (IOException e) {
                throw new RuntimeException("Failed to rollback last turn: " + file, e);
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
