package com.quanxiaoha.xiaohaairobot.service;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.quanxiaoha.xiaohaairobot.MybatisTestSupport;
import com.quanxiaoha.xiaohaairobot.domain.dos.ChatDO;
import com.quanxiaoha.xiaohaairobot.domain.dos.ChatMessageDO;
import com.quanxiaoha.xiaohaairobot.domain.mapper.ChatMapper;
import com.quanxiaoha.xiaohaairobot.domain.mapper.ChatMessageMapper;
import com.quanxiaoha.xiaohaairobot.service.ChatSessionService.TurnMeta;
import org.apache.ibatis.session.SqlSession;
import org.apache.ibatis.session.SqlSessionFactory;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * {@link ChatSessionService} 的集成测试 —— 连的是真 PostgreSQL。
 *
 * <p>验的是「归档一轮对话」这件事的完整效果:会话头建好、两条消息落进去、计数累加、状态写对。
 *
 * <p>⚠️ 测试数据用 {@code it-} 前缀的 uuid,每个用例结束都删掉,不污染库里的存量数据。
 */
class ChatSessionServiceTests {

    private static SqlSessionFactory factory;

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

    /** 用真 Mapper 搭一个 service(不依赖 Spring 代理,事务由测试自己 commit) */
    private ChatSessionService service(SqlSession session) {
        return new ChatSessionService(
                session.getMapper(ChatMapper.class),
                session.getMapper(ChatMessageMapper.class),
                MybatisTestSupport.catalog());
    }

    @Test
    @DisplayName("归档一轮对话 → 会话头 + 提问 + 回答都落库,计数正确")
    void recordTurn() {
        testUuid = "it-test-" + UUID.randomUUID();
        try (SqlSession session = factory.openSession()) {
            ChatSessionService service = service(session);

            service.record(testUuid, "你好呀", "你好呀,我是小哈",
                    new TurnMeta("deepseek-chat", 128), ChatSessionService.STATUS_COMPLETED);
            session.commit();

            ChatDO chat = session.getMapper(ChatMapper.class).selectByUuid(testUuid);
            assertNotNull(chat, "会话头应该被建出来");
            assertEquals("你好呀", chat.getSummary(), "摘要取首条提问");
            assertEquals("deepseek-chat", chat.getModel());
            assertEquals(2, chat.getMessageCount());
            assertEquals(128, chat.getTotalTokens());
            assertEquals(Boolean.FALSE, chat.getDeleted());

            List<ChatMessageDO> messages = session.getMapper(ChatMessageMapper.class)
                    .listByChatUuid(testUuid);
            assertEquals(2, messages.size());
            assertEquals(ChatSessionService.ROLE_USER, messages.get(0).getRole());
            assertEquals("你好呀", messages.get(0).getContent());
            assertEquals(ChatSessionService.ROLE_ASSISTANT, messages.get(1).getRole());
            assertEquals("你好呀,我是小哈", messages.get(1).getContent());
            assertEquals(ChatSessionService.STATUS_COMPLETED, messages.get(1).getStatus());
            assertEquals(128, messages.get(1).getTokenCount());
        }
    }

    @Test
    @DisplayName("归档失败的一轮 → 状态记成 interrupted,正文留空")
    void recordInterruptedTurn() {
        testUuid = "it-test-" + UUID.randomUUID();
        try (SqlSession session = factory.openSession()) {
            ChatSessionService service = service(session);

            // 模型没吐出正文(思考链吃光了 max_tokens):回答正文是空串
            service.record(testUuid, "讲个长故事", "",
                    new TurnMeta("deepseek-reasoner", null), ChatSessionService.STATUS_INTERRUPTED);
            session.commit();

            List<ChatMessageDO> messages = session.getMapper(ChatMessageMapper.class)
                    .listByChatUuid(testUuid);
            assertEquals(2, messages.size());
            assertEquals(ChatSessionService.STATUS_INTERRUPTED, messages.get(1).getStatus());
            assertEquals("", messages.get(1).getContent());
        }
    }

    @Test
    @DisplayName("同一 chatId 连续多轮 → 计数累加,摘要不被覆盖")
    void recordMultipleTurns() {
        testUuid = "it-test-" + UUID.randomUUID();
        try (SqlSession session = factory.openSession()) {
            ChatSessionService service = service(session);

            service.record(testUuid, "第一句", "第一个回答",
                    new TurnMeta("deepseek-chat", 100), ChatSessionService.STATUS_COMPLETED);
            service.record(testUuid, "第二句", "第二个回答",
                    new TurnMeta("deepseek-chat", 50), ChatSessionService.STATUS_COMPLETED);
            session.commit();

            ChatDO chat = session.getMapper(ChatMapper.class).selectByUuid(testUuid);
            assertEquals(4, chat.getMessageCount());
            assertEquals(150, chat.getTotalTokens());
            assertEquals("第一句", chat.getSummary(), "摘要取的是第一句,后续轮次不该覆盖它");
            assertEquals(4, session.getMapper(ChatMessageMapper.class).countByChatUuid(testUuid));
        }
    }

    @Test
    @DisplayName("首条提问超长 → 摘要截到列宽以内,这一轮照样归档")
    void recordTurnWithLongFirstMessage() {
        testUuid = "it-test-" + UUID.randomUUID();
        try (SqlSession session = factory.openSession()) {
            ChatSessionService service = service(session);

            // ⚠️ t_chat.summary 是 varchar(60):不截断就会插入失败,而归档失败是静默的
            //    (见 ChatTurnRecorder#record,只记一条 WARN)—— 整轮对话会悄悄丢掉
            String longMessage = "讲个很长的故事吧".repeat(50);
            service.record(testUuid, longMessage, "好",
                    new TurnMeta("deepseek-chat", 10), ChatSessionService.STATUS_COMPLETED);
            session.commit();

            ChatDO chat = session.getMapper(ChatMapper.class).selectByUuid(testUuid);
            assertNotNull(chat, "超长的首条提问也要归档成功");
            assertEquals(ChatSessionService.SUMMARY_MAX_LENGTH, chat.getSummary().length(),
                    "摘要要截到列宽以内");
            assertEquals(2, chat.getMessageCount());
        }
    }

    @Test
    @DisplayName("软删会话 → 从最近列表里消失")
    void softDelete() {
        testUuid = "it-test-" + UUID.randomUUID();
        try (SqlSession session = factory.openSession()) {
            ChatSessionService service = service(session);
            service.record(testUuid, "要删掉", "好", TurnMeta.empty(), ChatSessionService.STATUS_COMPLETED);
            session.commit();

            assertTrue(service.listChats(50).stream().anyMatch(c -> testUuid.equals(c.getUuid())));

            assertTrue(service.softDelete(testUuid));
            assertTrue(service.listChats(50).stream().noneMatch(c -> testUuid.equals(c.getUuid())));
        }
    }

    @Test
    @DisplayName("走了联网搜索的一轮 → 会话头和回答都记上 web_search")
    void recordWebSearchTurn() {
        testUuid = "it-test-" + UUID.randomUUID();
        try (SqlSession session = factory.openSession()) {
            ChatSessionService service = service(session);

            service.record(testUuid, "今天有什么新闻", "今天有这些新闻",
                    new TurnMeta("qwen3.5-omni-flash", 64, true), ChatSessionService.STATUS_COMPLETED);
            session.commit();

            // 会话头记的是「最近一轮有没有联网搜索」
            ChatDO chat = session.getMapper(ChatMapper.class).selectByUuid(testUuid);
            assertEquals(Boolean.TRUE, chat.getWebSearch(), "会话头应记下这一轮走了联网搜索");

            List<ChatMessageDO> messages = session.getMapper(ChatMessageMapper.class)
                    .listByChatUuid(testUuid);
            assertEquals(2, messages.size());
            // 提问那条是用户自己发的,没走搜索;回答那条才是模型联网搜出来的
            assertEquals(Boolean.FALSE, messages.get(0).getWebSearch());
            assertEquals(Boolean.TRUE, messages.get(1).getWebSearch(), "回答那条应记下走了联网搜索");
        }
    }

    @Test
    @DisplayName("回滚最后一轮 → 归档里那一轮(提问+回答)被删掉,计数跟着退")
    void deleteLastTurn() {
        testUuid = "it-test-" + UUID.randomUUID();
        try (SqlSession session = factory.openSession()) {
            ChatSessionService service = service(session);

            service.record(testUuid, "第一问", "第一答", new TurnMeta("MiniMax-M3", 100), ChatSessionService.STATUS_COMPLETED);
            service.record(testUuid, "第二问", "第二答", new TurnMeta("MiniMax-M3", 200), ChatSessionService.STATUS_COMPLETED);
            session.commit();

            int deleted = service.deleteLastTurn(testUuid);
            session.commit();

            assertEquals(2, deleted, "最后一轮是 提问+回答 两条");
            List<ChatMessageDO> left = session.getMapper(ChatMessageMapper.class).listByChatUuid(testUuid);
            assertEquals(2, left.size(), "应该只剩下第一轮");
            assertEquals("第一问", left.get(0).getContent());
            assertEquals("第一答", left.get(1).getContent());

            ChatDO chat = session.getMapper(ChatMapper.class).selectByUuid(testUuid);
            assertEquals(2, chat.getMessageCount(), "消息计数要跟着退");
            assertEquals(100, chat.getTotalTokens(), "token 消耗也要跟着退");
            // 回滚只撤掉那一轮,会话用的哪个模型不该跟着变
            assertEquals("MiniMax-M3", chat.getModel());
        }
    }

    @Test
    @DisplayName("回滚最后一轮 → 最后一轮只有提问(上一轮被打断)时,只删那一条")
    void deleteLastTurnInterrupted() {
        testUuid = "it-test-" + UUID.randomUUID();
        try (SqlSession session = factory.openSession()) {
            ChatSessionService service = service(session);

            service.record(testUuid, "第一问", "第一答", new TurnMeta("MiniMax-M3", 100), ChatSessionService.STATUS_COMPLETED);
            // 模拟「用户问了、模型还没答完就断了」:只有一条 user 消息
            session.getMapper(ChatMessageMapper.class).insert(ChatMessageDO.builder()
                    .chatUuid(testUuid)
                    .content("第二问")
                    .role(ChatSessionService.ROLE_USER)
                    .model(null)
                    .webSearch(false)
                    .status(ChatSessionService.STATUS_INTERRUPTED)
                    .tokenCount(0)
                    .build());
            session.commit();

            int deleted = service.deleteLastTurn(testUuid);
            session.commit();

            assertEquals(1, deleted, "没有回答的那一轮只删得掉提问那条");
            List<ChatMessageDO> left = session.getMapper(ChatMessageMapper.class).listByChatUuid(testUuid);
            assertEquals(2, left.size());
            assertEquals("第一问", left.get(0).getContent());
        }
    }

    @Test
    @DisplayName("回滚最后一轮 → 会话压根没有消息时返回 0,别抛异常")
    void deleteLastTurnNothing() {
        testUuid = "it-test-" + UUID.randomUUID();
        try (SqlSession session = factory.openSession()) {
            ChatSessionService service = service(session);

            assertEquals(0, service.deleteLastTurn(testUuid));
            assertEquals(0, service.deleteLastTurn(null));
            assertEquals(0, service.deleteLastTurn("  "));
        }
    }

    @Test
    @DisplayName("peekLastTurn → 成功的最后一轮:completed=true,问句认得出来")
    void peekLastTurnCompleted() {
        testUuid = "it-test-" + UUID.randomUUID();
        try (SqlSession session = factory.openSession()) {
            ChatSessionService service = service(session);

            service.record(testUuid, "第一问", "第一答",
                    new TurnMeta("MiniMax-M3", 100), ChatSessionService.STATUS_COMPLETED);
            session.commit();

            ChatSessionService.LastTurnView view = service.peekLastTurn(testUuid);
            assertTrue(view.exists());
            assertTrue(view.completed(), "成功的那一轮 → completed=true(记忆窗口里肯定有它)");
            assertEquals("第一问", view.question());
        }
    }

    @Test
    @DisplayName("peekLastTurn → 失败的最后一轮:completed=false(记忆窗口里压根没有这一轮)")
    void peekLastTurnFailed() {
        testUuid = "it-test-" + UUID.randomUUID();
        try (SqlSession session = factory.openSession()) {
            ChatSessionService service = service(session);

            service.record(testUuid, "第一问", "第一答",
                    new TurnMeta("MiniMax-M3", 100), ChatSessionService.STATUS_COMPLETED);
            // 失败的轮次:归档里留痕(正文为空、status=error),记忆窗口不收
            service.record(testUuid, "第二问", "",
                    new TurnMeta("MiniMax-M3", 0), ChatSessionService.STATUS_ERROR);
            session.commit();

            ChatSessionService.LastTurnView view = service.peekLastTurn(testUuid);
            assertTrue(view.exists());
            assertEquals(false, view.completed(),
                    "失败的最后一轮 → completed=false,回滚时记忆窗口一步都不能动");
            assertEquals("第二问", view.question());
        }
    }

    @Test
    @DisplayName("peekLastTurn → 没有消息 / 参数为空:exists=false,别抛异常")
    void peekLastTurnNothing() {
        testUuid = "it-test-" + UUID.randomUUID();
        try (SqlSession session = factory.openSession()) {
            ChatSessionService service = service(session);

            assertEquals(false, service.peekLastTurn(testUuid).exists());
            assertEquals(false, service.peekLastTurn(null).exists());
            assertEquals(false, service.peekLastTurn("  ").exists());
        }
    }
}
