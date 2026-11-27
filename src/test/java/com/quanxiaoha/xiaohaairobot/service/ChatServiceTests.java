package com.quanxiaoha.xiaohaairobot.service;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.quanxiaoha.xiaohaairobot.MybatisTestSupport;
import com.quanxiaoha.xiaohaairobot.config.ChatMemoryOperations;
import com.quanxiaoha.xiaohaairobot.domain.dos.ChatDO;
import com.quanxiaoha.xiaohaairobot.domain.dos.ChatMessageDO;
import com.quanxiaoha.xiaohaairobot.domain.mapper.ChatMapper;
import com.quanxiaoha.xiaohaairobot.domain.mapper.ChatMessageMapper;
import com.quanxiaoha.xiaohaairobot.enums.ResponseCodeEnum;
import com.quanxiaoha.xiaohaairobot.exception.BizException;
import com.quanxiaoha.xiaohaairobot.model.vo.chat.ChatMessagePageRspVO;
import com.quanxiaoha.xiaohaairobot.model.vo.chat.DeleteChatReqVO;
import com.quanxiaoha.xiaohaairobot.model.vo.chat.FindChatHistoryMessageReqVO;
import com.quanxiaoha.xiaohaairobot.model.vo.chat.DeleteChatRspVO;
import com.quanxiaoha.xiaohaairobot.model.vo.chat.NewChatReqVO;
import com.quanxiaoha.xiaohaairobot.model.vo.chat.NewChatRspVO;
import com.quanxiaoha.xiaohaairobot.model.vo.chat.RenameChatReqVO;
import com.quanxiaoha.xiaohaairobot.model.vo.chat.RenameChatRspVO;
import com.quanxiaoha.xiaohaairobot.model.vo.chat.RollbackTurnRspVO;
import org.apache.ibatis.session.SqlSession;
import org.apache.ibatis.session.SqlSessionFactory;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.ai.chat.memory.ChatMemoryRepository;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.messages.Message;
import org.springframework.ai.chat.messages.UserMessage;
import org.springframework.http.HttpStatus;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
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

    /** 记忆仓库的测试替身 —— 不连 Cassandra,只记录「谁被清过」 */
    private final StubMemoryRepository memoryRepository = new StubMemoryRepository();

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
        return new ChatServiceImpl(sessionService(session), new ChatMemoryOperations(memoryRepository));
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

            assertTrue(session.getMapper(ChatMapper.class).listLatestChats(ChatSessionService.SCENE_CHAT, 50).stream()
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

    @Test
    @DisplayName("删除对话 → 会话行没了、消息也跟着没了(外键级联)、记忆窗口也清了")
    void deleteChat() {
        try (SqlSession session = factory.openSession()) {
            ChatService service = service(session);

            // 先造一个「有消息」的会话:只删空会话验证不出级联
            NewChatRspVO rsp = service.newChat(NewChatReqVO.builder().message("要删掉的对话").build());
            testUuid = rsp.getUuid();
            sessionService(session).record(testUuid, "要删掉的对话", "好",
                    ChatSessionService.TurnMeta.empty(), ChatSessionService.STATUS_COMPLETED);
            session.commit();
            assertEquals(2, session.getMapper(ChatMessageMapper.class).countByChatUuid(testUuid),
                    "前置条件:这个会话得有消息");
            memoryRepository.saveAll(testUuid, List.of(new UserMessage("记忆里的内容")));

            DeleteChatRspVO deleteRsp = service.deleteChat(DeleteChatReqVO.builder().uuid(testUuid).build());
            session.commit();

            assertEquals(testUuid, deleteRsp.getUuid());
            assertTrue(deleteRsp.getDeleted());
            assertNull(session.getMapper(ChatMapper.class).selectByUuid(testUuid), "会话行应该没了");
            assertEquals(0, session.getMapper(ChatMessageMapper.class).countByChatUuid(testUuid),
                    "消息应该跟着外键级联一起没了");
            assertTrue(memoryRepository.findByConversationId(testUuid).isEmpty(), "记忆窗口也应该清掉");
        }
    }

    @Test
    @DisplayName("删除对话 → 会话不存在,404")
    void deleteChatNotFound() {
        try (SqlSession session = factory.openSession()) {
            ChatService service = service(session);

            BizException ex = assertThrows(BizException.class, () -> service.deleteChat(
                    DeleteChatReqVO.builder().uuid("不存在的会话-" + UUID.randomUUID()).build()));
            assertEquals(HttpStatus.NOT_FOUND, ex.getHttpStatus());
            assertEquals(ResponseCodeEnum.CHAT_NOT_FOUND.getErrorCode(), ex.getErrorCode());
        }
    }

    @Test
    @DisplayName("删除对话 → 软删过的会话也能彻底删(用户就是想把它连数据一起清掉)")
    void deleteChatAfterSoftDelete() {
        try (SqlSession session = factory.openSession()) {
            ChatService service = service(session);

            NewChatRspVO rsp = service.newChat(NewChatReqVO.builder().message("先软删").build());
            testUuid = rsp.getUuid();
            session.commit();
            assertTrue(sessionService(session).softDelete(testUuid));
            session.commit();

            service.deleteChat(DeleteChatReqVO.builder().uuid(testUuid).build());
            session.commit();

            assertNull(session.getMapper(ChatMapper.class).selectByUuid(testUuid),
                    "软删的行还在,彻底删应该把行本身也删掉");
        }
    }

    @Test
    @DisplayName("删除对话 → 记忆清不掉也不影响删除结果(数据已经删掉了)")
    void deleteChatSurvivesMemoryFailure() {
        try (SqlSession session = factory.openSession()) {
            ChatService service = service(session);

            NewChatRspVO rsp = service.newChat(NewChatReqVO.builder().message("记忆要挂").build());
            testUuid = rsp.getUuid();
            session.commit();

            memoryRepository.failOnDelete = true;

            // 不抛异常 —— 清理记忆失败只记 WARN
            DeleteChatRspVO deleteRsp = service.deleteChat(DeleteChatReqVO.builder().uuid(testUuid).build());
            session.commit();

            assertTrue(deleteRsp.getDeleted(), "删除照样算成功");
            assertNull(session.getMapper(ChatMapper.class).selectByUuid(testUuid), "数据还是删掉了");
        }
    }

    @Test
    @DisplayName("回滚最后一轮 → 归档和记忆窗口退的是同一轮(两边各 2 条)")
    void rollbackLastTurnRemovesSameTurnFromBoth() {
        try (SqlSession session = factory.openSession()) {
            ChatService service = service(session);

            NewChatRspVO created = service.newChat(NewChatReqVO.builder().message("第一问").build());
            testUuid = created.getUuid();
            session.commit();

            sessionService(session).record(testUuid, "第一问", "第一答",
                    new ChatSessionService.TurnMeta("MiniMax-M3", 100), ChatSessionService.STATUS_COMPLETED);
            sessionService(session).record(testUuid, "第二问", "第二答",
                    new ChatSessionService.TurnMeta("MiniMax-M3", 200), ChatSessionService.STATUS_COMPLETED);
            session.commit();

            // 记忆窗口:两轮都在(都是成功的)
            memoryRepository.saveAll(testUuid, List.of(
                    new UserMessage("第一问"), new AssistantMessage("第一答"),
                    new UserMessage("第二问"), new AssistantMessage("第二答")));

            RollbackTurnRspVO rsp = service.rollbackLastTurn(testUuid);
            session.commit();

            assertEquals(2, rsp.getMemoryMessages(), "记忆窗口要退掉第二轮");
            assertEquals(2, rsp.getArchivedMessages(), "归档也要退掉第二轮");

            List<Message> memoryLeft = memoryRepository.findByConversationId(testUuid);
            assertEquals(2, memoryLeft.size(), "记忆窗口里应该只剩第一轮");
            assertEquals("第一问", ((UserMessage) memoryLeft.get(0)).getText());

            List<ChatMessageDO> archived = session.getMapper(ChatMessageMapper.class).listByChatUuid(testUuid);
            assertEquals(2, archived.size(), "归档里也应该只剩第一轮");
            assertEquals("第一问", archived.get(0).getContent());
            assertEquals("第一答", archived.get(1).getContent());
        }
    }

    @Test
    @DisplayName("回滚最后一轮 → 最后一轮失败时,记忆窗口一步都不动(动了就退错轮)")
    void rollbackLastTurnKeepsMemoryWhenLastTurnFailed() {
        try (SqlSession session = factory.openSession()) {
            ChatService service = service(session);

            NewChatRspVO created = service.newChat(NewChatReqVO.builder().message("第一问").build());
            testUuid = created.getUuid();
            session.commit();

            // 第一轮成功、第二轮失败(模型超时 / 上游 500 —— 归档会留痕,记忆窗口不收)
            sessionService(session).record(testUuid, "第一问", "第一答",
                    new ChatSessionService.TurnMeta("MiniMax-M3", 100), ChatSessionService.STATUS_COMPLETED);
            sessionService(session).record(testUuid, "第二问", "",
                    new ChatSessionService.TurnMeta("MiniMax-M3", 0), ChatSessionService.STATUS_ERROR);
            session.commit();

            // 记忆窗口:只有成功的第一轮
            memoryRepository.saveAll(testUuid, List.of(
                    new UserMessage("第一问"), new AssistantMessage("第一答")));

            RollbackTurnRspVO rsp = service.rollbackLastTurn(testUuid);
            session.commit();

            assertEquals(0, rsp.getMemoryMessages(),
                    "记忆窗口里压根没有第二轮 —— 这时候退「最后一轮」退掉的是第一轮,模型会凭空忘掉上一个问题");
            assertEquals(2, rsp.getArchivedMessages(), "归档里失败的第二轮要退掉");

            List<Message> memoryLeft = memoryRepository.findByConversationId(testUuid);
            assertEquals(2, memoryLeft.size(), "第一轮必须原封不动");
            assertEquals("第一问", ((UserMessage) memoryLeft.get(0)).getText());
            assertEquals("第一答", ((AssistantMessage) memoryLeft.get(1)).getText());

            List<ChatMessageDO> archived = session.getMapper(ChatMessageMapper.class).listByChatUuid(testUuid);
            assertEquals(2, archived.size(), "归档里应该只剩第一轮");
            assertEquals("第一问", archived.get(0).getContent());
        }
    }

    @Test
    @DisplayName("回滚最后一轮 → 会话压根没有消息时,两处都是 0,不抛异常")
    void rollbackLastTurnOnEmptySession() {
        try (SqlSession session = factory.openSession()) {
            ChatService service = service(session);

            NewChatRspVO created = service.newChat(NewChatReqVO.builder().message("空的").build());
            testUuid = created.getUuid();
            session.commit();

            RollbackTurnRspVO rsp = service.rollbackLastTurn(testUuid);
            session.commit();

            assertEquals(0, rsp.getMemoryMessages());
            assertEquals(0, rsp.getArchivedMessages());
        }
    }

    @Test
    @DisplayName("查历史消息 → 不传游标拿最新的一页,游标往回翻,还带上一共多少轮")
    void findChatHistoryMessagesPagesBackwards() {
        try (SqlSession session = factory.openSession()) {
            ChatService service = service(session);

            NewChatRspVO created = service.newChat(NewChatReqVO.builder().message("第一问").build());
            testUuid = created.getUuid();
            session.commit();

            // 归档三轮(每轮 = 一条提问 + 一条回答)
            for (int i = 1; i <= 3; i++) {
                sessionService(session).record(testUuid, "第" + i + "问", "第" + i + "答",
                        new ChatSessionService.TurnMeta("MiniMax-M3", 100), ChatSessionService.STATUS_COMPLETED);
            }
            session.commit();

            // 第一页:不传游标 → 最新的一页,页内按时间正序(先问后答)
            FindChatHistoryMessageReqVO req = new FindChatHistoryMessageReqVO();
            req.setChatId(testUuid);
            req.setSize(2);
            ChatMessagePageRspVO first = service.findChatHistoryMessages(req);
            assertEquals(2, first.getData().size(), "一页两条");
            assertEquals("第3问", first.getData().get(0).getContent(), "不传游标拿的是最新的一页,页内先问后答");
            assertEquals("第3答", first.getData().get(1).getContent());
            assertTrue(first.isHasMore(), "还有更早的");
            assertNotNull(first.getNextCursor(), "有下一页就得给游标");
            assertEquals(3L, first.getTotalTurns(), "这个会话一共三轮 —— 前端靠它算轮次号");

            // 第二页:把游标原样传回去 → 更早的一页
            FindChatHistoryMessageReqVO older = new FindChatHistoryMessageReqVO();
            older.setChatId(testUuid);
            older.setSize(2);
            older.setCursor(first.getNextCursor());
            ChatMessagePageRspVO second = service.findChatHistoryMessages(older);
            assertEquals(2, second.getData().size());
            assertEquals("第2问", second.getData().get(0).getContent(), "翻到更早的一页");
            assertTrue(second.isHasMore(), "还有更早的一页");

            // 第三页:翻到头
            FindChatHistoryMessageReqVO oldest = new FindChatHistoryMessageReqVO();
            oldest.setChatId(testUuid);
            oldest.setSize(2);
            oldest.setCursor(second.getNextCursor());
            ChatMessagePageRspVO third = service.findChatHistoryMessages(oldest);
            assertEquals(2, third.getData().size());
            assertEquals("第1问", third.getData().get(0).getContent());
            assertFalse(third.isHasMore(), "已经翻到头了");
            assertNull(third.getNextCursor(), "到底了就没有下一页游标");
            assertEquals(3L, third.getTotalTurns(), "总轮数不随翻页变");
        }
    }

    @Test
    @DisplayName("查历史消息 → 一轮都没发过时,总轮数是 0")
    void findChatHistoryMessagesOnEmptySession() {
        try (SqlSession session = factory.openSession()) {
            ChatService service = service(session);

            NewChatRspVO created = service.newChat(NewChatReqVO.builder().message("空的").build());
            testUuid = created.getUuid();
            session.commit();

            FindChatHistoryMessageReqVO req = new FindChatHistoryMessageReqVO();
            req.setChatId(testUuid);
            ChatMessagePageRspVO rsp = service.findChatHistoryMessages(req);
            assertEquals(0, rsp.getData().size());
            assertFalse(rsp.isHasMore());
            assertEquals(0L, rsp.getTotalTurns());
        }
    }

    /**
     * 记忆仓库的测试替身 —— 不连 Cassandra,只记录「哪个会话被清过」,
     * 并且能模拟「清理时炸了」。
     */
    private static class StubMemoryRepository implements ChatMemoryRepository {

        /** 各会话的记忆窗口 */
        private final Map<String, List<Message>> windows = new HashMap<>();

        /** 模拟 Cassandra 挂了 */
        private boolean failOnDelete;

        @Override
        public List<String> findConversationIds() {
            return List.copyOf(windows.keySet());
        }

        @Override
        public List<Message> findByConversationId(String conversationId) {
            return windows.getOrDefault(conversationId, List.of());
        }

        @Override
        public void saveAll(String conversationId, List<Message> messages) {
            windows.put(conversationId, List.copyOf(messages));
        }

        @Override
        public void deleteByConversationId(String conversationId) {
            if (failOnDelete) {
                throw new IllegalStateException("Cassandra 挂了");
            }
            windows.remove(conversationId);
        }
    }
}
