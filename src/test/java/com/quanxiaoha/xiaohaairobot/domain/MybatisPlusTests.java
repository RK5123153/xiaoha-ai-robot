package com.quanxiaoha.xiaohaairobot.domain;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.quanxiaoha.xiaohaairobot.MybatisTestSupport;
import com.quanxiaoha.xiaohaairobot.domain.dos.AiModelDO;
import com.quanxiaoha.xiaohaairobot.domain.dos.ChatDO;
import com.quanxiaoha.xiaohaairobot.domain.dos.ChatMessageDO;
import com.quanxiaoha.xiaohaairobot.domain.mapper.AiModelMapper;
import com.quanxiaoha.xiaohaairobot.domain.mapper.ChatMapper;
import com.quanxiaoha.xiaohaairobot.domain.mapper.ChatMessageMapper;
import com.quanxiaoha.xiaohaairobot.service.ChatSessionService;
import org.apache.ibatis.session.SqlSession;
import org.apache.ibatis.session.SqlSessionFactory;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * MyBatis Plus + PostgreSQL 的集成测试 —— 连的是真库(不是内存库)。
 *
 * <p>验三件事:
 * <ol>
 *   <li>DO 的驼峰字段 ↔ 数据库的下划线列映射对得上(chatUuid ↔ chat_uuid、messageCount ↔ message_count);</li>
 *   <li>主键自增能回填({@code IdType.AUTO});</li>
 *   <li>Mapper 里手写的 SQL(按 uuid 查、软删、累加计数)真的能跑。</li>
 * </ol>
 *
 * <p>⚠️ 测试数据用 {@code it-} 前缀的 uuid,每个用例结束都删掉(外键级联把消息一起带走),不污染库里的存量数据。
 */
class MybatisPlusTests {

    private static SqlSessionFactory factory;

    /** 本次测试造出来的会话 uuid(每个用例单独一个) */
    private String testUuid;

    @BeforeAll
    static void setUp() throws Exception {
        factory = MybatisTestSupport.sessionFactory();
    }

    @AfterEach
    void cleanUp() {
        if (testUuid == null) {
            return;
        }
        try (SqlSession session = factory.openSession()) {
            ChatMapper chatMapper = session.getMapper(ChatMapper.class);
            // 删 t_chat 会靠外键级联删掉 t_chat_message
            chatMapper.delete(new LambdaQueryWrapper<ChatDO>().eq(ChatDO::getUuid, testUuid));
            session.commit();
        } finally {
            testUuid = null;
        }
    }

    /** 造一个只属于本次测试的会话 uuid */
    private String newUuid() {
        testUuid = "it-test-" + UUID.randomUUID();
        return testUuid;
    }

    @Test
    @DisplayName("插入会话 → 自增主键回填 + 驼峰/下划线列映射正确")
    void insertAndReadBack() {
        String uuid = newUuid();
        try (SqlSession session = factory.openSession()) {
            ChatMapper chatMapper = session.getMapper(ChatMapper.class);

            chatMapper.insert(ChatDO.builder()
                    .uuid(uuid)
                    .summary("集成测试会话")
                    .model("deepseek-chat")
                    .webSearch(false)
                    .messageCount(0)
                    .totalTokens(0)
                    .deleted(false)
                    .build());
            session.commit();

            // 主键自增回填了没有
            ChatDO inserted = chatMapper.selectByUuid(uuid);
            assertNotNull(inserted, "刚插进去的会话应该查得到");
            assertNotNull(inserted.getId(), "IdType.AUTO 应该把自增主键回填到 DO 上");
            assertEquals(uuid, inserted.getUuid());
            assertEquals("集成测试会话", inserted.getSummary());
            assertEquals("deepseek-chat", inserted.getModel());
            assertEquals(0, inserted.getMessageCount());
            // create_time / update_time 没给值 → 走数据库的 CURRENT_TIMESTAMP 默认值
            assertNotNull(inserted.getCreateTime(), "create_time 应该有数据库默认值");
            assertNotNull(inserted.getUpdateTime(), "update_time 应该有数据库默认值");
        }
    }

    @Test
    @DisplayName("会话场景 → 列表只列普通聊天,AI 客服的会话不混进侧边栏")
    void sceneFiltering() {
        String chatUuid = newUuid();
        String csUuid = "it-test-" + UUID.randomUUID();
        try (SqlSession session = factory.openSession()) {
            ChatMapper chatMapper = session.getMapper(ChatMapper.class);

            chatMapper.insert(ChatDO.builder()
                    .uuid(chatUuid).scene(ChatSessionService.SCENE_CHAT)
                    .summary("普通聊天").deleted(false)
                    .messageCount(0).totalTokens(0).webSearch(false).build());
            // AI 客服场景的会话
            chatMapper.insert(ChatDO.builder()
                    .uuid(csUuid).scene(ChatSessionService.SCENE_CUSTOMER_SERVICE)
                    .summary("AI 客服会话").deleted(false)
                    .messageCount(0).totalTokens(0).webSearch(false).build());
            session.commit();

            // 场景读得回来
            assertEquals(ChatSessionService.SCENE_CHAT, chatMapper.selectByUuid(chatUuid).getScene());
            assertEquals(ChatSessionService.SCENE_CUSTOMER_SERVICE, chatMapper.selectByUuid(csUuid).getScene());

            // ⚠️ 列表只列 scene='chat' 的:AI 客服的会话不该出现在普通聊天的侧边栏里
            List<ChatDO> list = chatMapper.listLatestChats(ChatSessionService.SCENE_CHAT, 100);
            assertTrue(list.stream().anyMatch(c -> chatUuid.equals(c.getUuid())), "普通会话应该在列表里");
            assertFalse(list.stream().anyMatch(c -> csUuid.equals(c.getUuid())), "AI 客服的会话不该混进列表");

            // 按另一个场景查,拿到的就是另一批
            List<ChatDO> csList = chatMapper.listLatestChats(ChatSessionService.SCENE_CUSTOMER_SERVICE, 100);
            assertTrue(csList.stream().anyMatch(c -> csUuid.equals(c.getUuid())), "换个场景查就该查到它");
        } finally {
            // 把 AI 客服那行也清掉(cleanUp 只清 testUuid)
            try (SqlSession session = factory.openSession()) {
                session.getMapper(ChatMapper.class)
                        .delete(new LambdaQueryWrapper<ChatDO>().eq(ChatDO::getUuid, csUuid));
                session.commit();
            }
        }
    }

    @Test
    @DisplayName("插入消息 → 按 chat_uuid 查出来,顺序和字段都对")
    void insertAndListMessages() {
        String uuid = newUuid();
        try (SqlSession session = factory.openSession()) {
            ChatMapper chatMapper = session.getMapper(ChatMapper.class);
            ChatMessageMapper messageMapper = session.getMapper(ChatMessageMapper.class);

            chatMapper.insert(ChatDO.builder()
                    .uuid(uuid).summary("带消息的会话").deleted(false)
                    .messageCount(0).totalTokens(0).webSearch(false).build());

            messageMapper.insert(ChatMessageDO.builder()
                    .chatUuid(uuid).content("你好").role("user")
                    .status("completed").tokenCount(0).webSearch(false).build());
            messageMapper.insert(ChatMessageDO.builder()
                    .chatUuid(uuid).content("你好呀").role("assistant").model("deepseek-chat")
                    .status("completed").tokenCount(128).webSearch(false).build());
            session.commit();

            List<ChatMessageDO> messages = messageMapper.listByChatUuid(uuid);
            assertEquals(2, messages.size());
            // 顺序 = id 递增 = 时间顺序
            assertEquals("user", messages.get(0).getRole());
            assertEquals("你好", messages.get(0).getContent());
            assertEquals("assistant", messages.get(1).getRole());
            assertEquals("deepseek-chat", messages.get(1).getModel());
            assertEquals(128, messages.get(1).getTokenCount());
            assertEquals(2L, messageMapper.countByChatUuid(uuid));
        }
    }

    @Test
    @DisplayName("累加计数 → message_count / total_tokens 跟着涨")
    void accumulateCounters() {
        String uuid = newUuid();
        try (SqlSession session = factory.openSession()) {
            ChatMapper chatMapper = session.getMapper(ChatMapper.class);

            chatMapper.insert(ChatDO.builder()
                    .uuid(uuid).summary("计数用").deleted(false)
                    .messageCount(0).totalTokens(0).webSearch(false).build());
            session.commit();

            chatMapper.accumulate(uuid, 2, 128, "deepseek-chat", false);
            chatMapper.accumulate(uuid, 2, 64, null, true);
            session.commit();

            ChatDO chat = chatMapper.selectByUuid(uuid);
            assertEquals(4, chat.getMessageCount());
            assertEquals(192, chat.getTotalTokens());
            // model 传 null 时保留原来的值,不能被抹成空
            assertEquals("deepseek-chat", chat.getModel());
            // web_search 记的是「最近一轮」有没有联网搜索
            assertEquals(Boolean.TRUE, chat.getWebSearch());
        }
    }

    @Test
    @DisplayName("软删 → 从最近列表里消失,再对话能复活")
    void softDeleteAndRevive() {
        String uuid = newUuid();
        try (SqlSession session = factory.openSession()) {
            ChatMapper chatMapper = session.getMapper(ChatMapper.class);

            chatMapper.insert(ChatDO.builder()
                    .uuid(uuid).summary("待删除").deleted(false)
                    .messageCount(0).totalTokens(0).webSearch(false).build());
            session.commit();

            assertTrue(chatMapper.listLatestChats(ChatSessionService.SCENE_CHAT, 50).stream().anyMatch(c -> uuid.equals(c.getUuid())),
                    "刚建的会话应该在最近列表里");

            assertEquals(1, chatMapper.softDeleteByUuid(uuid));
            session.commit();

            assertFalse(chatMapper.listLatestChats(ChatSessionService.SCENE_CHAT, 50).stream().anyMatch(c -> uuid.equals(c.getUuid())),
                    "软删之后不该再出现在最近列表里");
            // 再删一次没有行可改
            assertEquals(0, chatMapper.softDeleteByUuid(uuid));

            assertEquals(1, chatMapper.reviveByUuid(uuid));
            session.commit();
            assertTrue(chatMapper.listLatestChats(ChatSessionService.SCENE_CHAT, 50).stream().anyMatch(c -> uuid.equals(c.getUuid())),
                    "复活之后应该重新出现在最近列表里");
        }
    }

    @Test
    @DisplayName("读模型清单 → 按 code 查得到,清单按 sort_no 排")
    void readModelCatalog() {
        try (SqlSession session = factory.openSession()) {
            AiModelMapper mapper = session.getMapper(AiModelMapper.class);

            List<AiModelDO> models = mapper.listEnabled();
            assertFalse(models.isEmpty(), "t_ai_model 里应该有启用的模型");

            // sort_no 必须递增(排序生效)
            for (int i = 1; i < models.size(); i++) {
                assertTrue(models.get(i - 1).getSortNo() <= models.get(i).getSortNo(),
                        "模型清单应按 sort_no 升序");
            }

            AiModelDO first = models.get(0);
            AiModelDO byCode = mapper.selectByCode(first.getCode());
            assertNotNull(byCode, "按 code 应该查得到");
            assertEquals(first.getId(), byCode.getId());
            assertEquals(first.getName(), byCode.getName());
        }
    }

    @Test
    @DisplayName("按 id 删消息 → 空列表直接返回 0(不拼出 id IN (),不报语法错)")
    void deleteByIdsInChatWithEmptyList() {
        try (SqlSession session = factory.openSession()) {
            ChatMessageMapper mapper = session.getMapper(ChatMessageMapper.class);

            assertEquals(0, mapper.deleteByIdsInChat("it-test-空", List.of()),
                    "没有要删的 → 返回 0,不是一次 SQL 语法错");
            assertEquals(0, mapper.deleteByIdsInChat("it-test-空", null),
                    "null 也一样拦在门外");
        }
    }
}
