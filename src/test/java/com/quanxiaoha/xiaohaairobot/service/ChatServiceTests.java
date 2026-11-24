package com.quanxiaoha.xiaohaairobot.service;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.quanxiaoha.xiaohaairobot.MybatisTestSupport;
import com.quanxiaoha.xiaohaairobot.domain.dos.ChatDO;
import com.quanxiaoha.xiaohaairobot.domain.mapper.ChatMapper;
import com.quanxiaoha.xiaohaairobot.domain.mapper.ChatMessageMapper;
import com.quanxiaoha.xiaohaairobot.model.vo.chat.NewChatReqVO;
import com.quanxiaoha.xiaohaairobot.model.vo.chat.NewChatRspVO;
import org.apache.ibatis.session.SqlSession;
import org.apache.ibatis.session.SqlSessionFactory;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * {@link ChatService} 的集成测试 —— 连的是真 PostgreSQL。
 *
 * <p>验的是「新建对话」这件事的完整效果:发一个 uuid、算出摘要、把会话头写进 {@code t_chat}。
 *
 * <p>⚠️ 测试数据用 {@code it-} 前缀的 uuid,每个用例结束都删掉,不污染库里的存量数据。
 */
class ChatServiceTests {

    private static SqlSessionFactory factory;

    /** 本轮测试造出来的会话 uuid(用完清掉) */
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
            session.getMapper(ChatMapper.class)
                    .delete(new LambdaQueryWrapper<ChatDO>().eq(ChatDO::getUuid, testUuid));
            session.commit();
        } finally {
            testUuid = null;
        }
    }

    /** 用真 Mapper 搭一套 service(不依赖 Spring 代理,事务由测试自己 commit) */
    private ChatService service(SqlSession session) {
        return new ChatServiceImpl(sessionService(session));
    }

    /** 归档服务(测「会话存不存在」这类问题时直接用它) */
    private ChatSessionService sessionService(SqlSession session) {
        return new ChatSessionService(
                session.getMapper(ChatMapper.class),
                session.getMapper(ChatMessageMapper.class),
                MybatisTestSupport.catalog());
    }

    @Test
    @DisplayName("新建对话 → 发一个 uuid + 摘要,会话头落库")
    void newChat() {
        try (SqlSession session = factory.openSession()) {
            ChatService service = service(session);

            NewChatRspVO rsp = service.newChat(NewChatReqVO.builder().message("你好").build());
            testUuid = rsp.getUuid();

            assertNotNull(rsp.getUuid(), "应该发一个 uuid");
            assertTrue(rsp.getUuid().length() == 36, "应该是标准 UUID:" + rsp.getUuid());
            assertEquals("你好", rsp.getSummary(), "短提问原样当摘要");
            session.commit();

            ChatDO chat = session.getMapper(ChatMapper.class).selectByUuid(testUuid);
            assertNotNull(chat, "会话头应该被建出来");
            assertEquals("你好", chat.getSummary());
            assertEquals(0, chat.getMessageCount(), "还没发问,消息数应该是 0");
            assertEquals(Boolean.FALSE, chat.getDeleted());
            assertEquals("MiniMax-M3", chat.getModel(), "空会话先记配置的默认模型");
        }
    }

    @Test
    @DisplayName("新建对话 → 长提问截断成摘要")
    void newChatWithLongMessage() {
        try (SqlSession session = factory.openSession()) {
            ChatService service = service(session);

            NewChatRspVO rsp = service.newChat(NewChatReqVO.builder()
                    .message("讲个很长的故事吧".repeat(50))
                    .build());
            testUuid = rsp.getUuid();

            assertEquals(ChatSessionService.SUMMARY_MAX_LENGTH, rsp.getSummary().length(),
                    "摘要长度不能超过上限(t_chat.summary 是 varchar(60))");
            assertTrue(rsp.getSummary().endsWith("…"));
        }
    }

    @Test
    @DisplayName("新建对话 → 只建会话头,不写提问(提问由聊天接口归档)")
    void newChatDoesNotArchiveMessage() {
        try (SqlSession session = factory.openSession()) {
            ChatService service = service(session);

            NewChatRspVO rsp = service.newChat(NewChatReqVO.builder().message("你好").build());
            testUuid = rsp.getUuid();
            session.commit();

            assertEquals(0, session.getMapper(ChatMessageMapper.class).countByChatUuid(testUuid),
                    "新建对话只写会话头,不写消息");
        }
    }

    @Test
    @DisplayName("新建对话 → 会话存在(有会话头),但一条消息都没有")
    void newChatSessionExistsWithoutMessages() {
        try (SqlSession session = factory.openSession()) {
            NewChatRspVO rsp = service(session).newChat(NewChatReqVO.builder().message("你好").build());
            testUuid = rsp.getUuid();
            session.commit();

            // 「会话在、但还没发过问」要和「压根没这个会话」分得开:
            // 前者查历史是空列表,后者才是 404。
            assertTrue(sessionService(session).exists(testUuid), "新建出来的会话应该存在");
            assertTrue(sessionService(session).listMessages(testUuid).isEmpty(), "但还没有消息");
            assertTrue(!sessionService(session).exists("不存在的会话-" + testUuid), "没建过的会话不该存在");
        }
    }

    @Test
    @DisplayName("新建对话 → 会话立刻出现在最近会话列表里")
    void newChatAppearsInList() {
        try (SqlSession session = factory.openSession()) {
            ChatService service = service(session);

            NewChatRspVO rsp = service.newChat(NewChatReqVO.builder().message("列个会话").build());
            testUuid = rsp.getUuid();
            session.commit();

            assertTrue(session.getMapper(ChatMapper.class).listRecent(50).stream()
                            .anyMatch(c -> testUuid.equals(c.getUuid())),
                    "新会话应该出现在最近列表里");
        }
    }
}
