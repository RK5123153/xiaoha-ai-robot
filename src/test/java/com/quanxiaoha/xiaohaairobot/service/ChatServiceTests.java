package com.quanxiaoha.xiaohaairobot.service;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.quanxiaoha.xiaohaairobot.MybatisTestSupport;
import com.quanxiaoha.xiaohaairobot.domain.dos.ChatDO;
import com.quanxiaoha.xiaohaairobot.domain.mapper.ChatMapper;
import com.quanxiaoha.xiaohaairobot.domain.mapper.ChatMessageMapper;
import com.quanxiaoha.xiaohaairobot.enums.ResponseCodeEnum;
import com.quanxiaoha.xiaohaairobot.exception.BizException;
import com.quanxiaoha.xiaohaairobot.model.vo.chat.NewChatReqVO;
import com.quanxiaoha.xiaohaairobot.model.vo.chat.NewChatRspVO;
import com.quanxiaoha.xiaohaairobot.model.vo.chat.RenameChatReqVO;
import com.quanxiaoha.xiaohaairobot.model.vo.chat.RenameChatRspVO;
import org.apache.ibatis.session.SqlSession;
import org.apache.ibatis.session.SqlSessionFactory;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * {@link ChatService} 的集成测试 —— 连的是真 PostgreSQL。
 *
 * <p>验的是「新建对话」这件事的完整效果:发一个 uuid、算出摘要、把会话头写进 {@code t_chat}。
 *
 * <p>⚠️ 测试数据用 {@code it-} 前缀的 uuid,每个用例结束都删掉,不污染存量数据。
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

            assertTrue(session.getMapper(ChatMapper.class).listLatestChats(50).stream()
                            .anyMatch(c -> testUuid.equals(c.getUuid())),
                    "新会话应该出现在最近列表里");
        }
    }

    @Test
    @DisplayName("重命名摘要 → t_chat.summary 真的改了")
    void renameChatSummary() {
        try (SqlSession session = factory.openSession()) {
            ChatService service = service(session);

            NewChatRspVO rsp = service.newChat(NewChatReqVO.builder().message("原来的标题").build());
            testUuid = rsp.getUuid();
            session.commit();

            Long chatId = session.getMapper(ChatMapper.class).selectByUuid(testUuid).getId();

            RenameChatRspVO renameRsp = service.renameChatSummary(RenameChatReqVO.builder()
                    .id(chatId)
                    .summary("重命名摘要")
                    .build());
            session.commit();

            assertEquals("重命名摘要", renameRsp.getSummary(), "响应要回带实际入库的摘要");
            ChatDO chat = session.getMapper(ChatMapper.class).selectByUuid(testUuid);
            assertEquals("重命名摘要", chat.getSummary(), "库里应该真的改了");
            // ⚠️ 只改 summary 一列:别把消息数、token 这些累计值带坏
            assertEquals(0, chat.getMessageCount());
        }
    }

    @Test
    @DisplayName("重命名摘要 → 超长的标题截断到列宽以内(t_chat.summary 是 varchar(60))")
    void renameChatSummaryTruncates() {
        try (SqlSession session = factory.openSession()) {
            ChatService service = service(session);

            NewChatRspVO rsp = service.newChat(NewChatReqVO.builder().message("要改名").build());
            testUuid = rsp.getUuid();
            session.commit();

            Long chatId = session.getMapper(ChatMapper.class).selectByUuid(testUuid).getId();

            RenameChatRspVO renameRsp = service.renameChatSummary(RenameChatReqVO.builder()
                    .id(chatId)
                    .summary("长".repeat(100))
                    .build());
            session.commit();

            assertEquals(ChatSessionService.SUMMARY_MAX_LENGTH, renameRsp.getSummary().length(),
                    "超长标题要截断,不然插入就会报 value too long");
            assertEquals(renameRsp.getSummary(),
                    session.getMapper(ChatMapper.class).selectByUuid(testUuid).getSummary(),
                    "回带的摘要要和库里存的一致");
        }
    }

    @Test
    @DisplayName("重命名摘要 → 会话不存在,404(别假装改成功了)")
    void renameChatSummaryNotFound() {
        try (SqlSession session = factory.openSession()) {
            ChatService service = service(session);

            BizException ex = assertThrows(BizException.class, () -> service.renameChatSummary(
                    RenameChatReqVO.builder().id(999999L).summary("改个名").build()));
            assertEquals(HttpStatus.NOT_FOUND, ex.getHttpStatus());
            assertEquals(ResponseCodeEnum.CHAT_NOT_FOUND.getErrorCode(), ex.getErrorCode());
        }
    }

    @Test
    @DisplayName("重命名摘要 → 已软删的会话也改不了(列表里都看不见它)")
    void renameChatSummarySoftDeleted() {
        try (SqlSession session = factory.openSession()) {
            ChatService service = service(session);

            NewChatRspVO rsp = service.newChat(NewChatReqVO.builder().message("待删").build());
            testUuid = rsp.getUuid();
            session.commit();

            Long chatId = session.getMapper(ChatMapper.class).selectByUuid(testUuid).getId();
            assertTrue(sessionService(session).softDelete(testUuid));
            session.commit();

            BizException ex = assertThrows(BizException.class, () -> service.renameChatSummary(
                    RenameChatReqVO.builder().id(chatId).summary("改个名").build()));
            assertEquals(HttpStatus.NOT_FOUND, ex.getHttpStatus());
        }
    }
}
