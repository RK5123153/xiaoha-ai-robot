package com.quanxiaoha.xiaohaairobot.service;

import com.quanxiaoha.xiaohaairobot.config.ModelCatalogProperties;
import com.quanxiaoha.xiaohaairobot.domain.dos.ChatDO;
import com.quanxiaoha.xiaohaairobot.domain.dos.ChatMessageDO;
import com.quanxiaoha.xiaohaairobot.domain.mapper.ChatMapper;
import com.quanxiaoha.xiaohaairobot.domain.mapper.ChatMessageMapper;
import com.quanxiaoha.xiaohaairobot.utils.StringUtil;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.List;

/**
 * 会话归档服务 —— 把每一轮对话写进 PostgreSQL({@code t_chat} + {@code t_chat_message})。
 *
 * <p><b>它和 Cassandra 的分工</b>:
 * <ul>
 *   <li>Cassandra(t_chat 的「上下文窗口」):只保留最近 N 条消息,每轮写一行窗口快照,
 *       靠 TTL 过期回收 —— 用来给模型当上下文,滚动窗口之外的历史<b>查不到</b>。</li>
 *   <li>PostgreSQL(本服务):<b>完整留档</b>,每轮消息都单独一行,永不自动回收 ——
 *       用来做「会话列表」「历史回看」「用量统计」。</li>
 * </ul>
 * 两边不冲突:一个是「给模型看的近场」,一个是「给人看的全量」。
 *
 * <p>⚠️ <b>失败不能影响对话</b>:数据库挂了只该丢归档,不该让用户的对话报 500。
 * 所以本类的方法<b>不吞异常</b>(事务要能回滚,半截的一轮不能留),
 * 由调用方(ChatSupport)兜住异常并记 WARN。
 */
@Service
public class ChatSessionService {

    /** 角色:用户提问(数据库 CHECK 约束只允许这三个值) */
    public static final String ROLE_USER = "user";
    /** 角色:助手回答 */
    public static final String ROLE_ASSISTANT = "assistant";

    /** 状态:本轮正常完成 */
    public static final String STATUS_COMPLETED = "completed";
    /** 状态:模型没吐出正文(思考链吃光 max_tokens,或流被掐断) */
    public static final String STATUS_INTERRUPTED = "interrupted";
    /** 状态:调用出错(上游报错 / 连接断了) */
    public static final String STATUS_ERROR = "error";

    /**
     * 摘要最长多少字 —— 别调大:{@code t_chat.summary} 是 {@code varchar(60)},超了插入会报错。
     *
     * <p>而归档失败是<b>静默</b>的(见 {@code ChatSupport#archive}:只记一条 WARN),
     * 结果是首条提问一长,整轮对话都不进归档。
     */
    public static final int SUMMARY_MAX_LENGTH = 60;

    private final ChatMapper chatMapper;
    private final ChatMessageMapper messageMapper;

    /** 新建会话时记的默认模型名 —— 会话还没发过问,先按配置的默认模型记着 */
    private final String defaultModelName;

    public ChatSessionService(ChatMapper chatMapper, ChatMessageMapper messageMapper,
                              ModelCatalogProperties catalog) {
        this.chatMapper = chatMapper;
        this.messageMapper = messageMapper;
        this.defaultModelName = (catalog == null) ? null : catalog.resolveDefaultModel();
    }

    /**
     * 一轮对话的元信息 —— 模型名、token 用量、这一轮有没有走联网搜索。
     *
     * @param model       产出这条回答的模型 ID(拿不到可以为 null)
     * @param totalTokens 本轮消耗的 token 总数(拿不到可以为 null)
     * @param webSearch   这一轮是否走了联网搜索
     */
    public record TurnMeta(String model, Integer totalTokens, boolean webSearch) {

        /**
         * 常见的「不联网搜索」那一轮 —— 少写一个参数。
         */
        public TurnMeta(String model, Integer totalTokens) {
            this(model, totalTokens, false);
        }

        /** 空的元信息 —— 拿不到模型名 / token 时用 */
        public static TurnMeta empty() {
            return new TurnMeta(null, null, false);
        }

        /**
         * 补上「这一轮是否联网搜索」—— 联网搜索是<b>请求参数</b>,模型响应里没有,
         * 只能由发起请求的那一层告诉归档层。
         */
        public TurnMeta withWebSearch(boolean webSearch) {
            return new TurnMeta(model, totalTokens, webSearch);
        }
    }

    /**
     * 归档一轮对话:会话头 + 两条消息(提问 + 回答)。
     *
     * <p>事务方法:用户提问和助手回答要么都写进去,要么都不写 —— 不能留「有提问没回答」的半截一轮。
     *
     * @param chatUuid       会话 uuid(= 前端传的 chatId)
     * @param userMessage    用户提问
     * @param assistantAnswer 助手回答(失败时传空串)
     * @param meta           模型名 / token 用量
     * @param status         本轮状态(见 STATUS_* 常量)
     */
    @Transactional(rollbackFor = Exception.class)
    public void record(String chatUuid, String userMessage, String assistantAnswer,
                       TurnMeta meta, String status) {
        if (chatUuid == null || chatUuid.isBlank()) {
            return;
        }
        String model = (meta == null) ? null : meta.model();
        int tokens = (meta == null || meta.totalTokens() == null) ? 0 : meta.totalTokens();
        // 本轮有没有走联网搜索(请求参数,模型响应里没有)
        boolean webSearch = (meta != null) && meta.webSearch();

        ensureChatRow(chatUuid, userMessage, model);

        // 提问那条:模型名留 null(它不是模型产出的),token 记 0;没走搜索(搜索发生在模型那一侧)
        messageMapper.insert(ChatMessageDO.builder()
                .chatUuid(chatUuid)
                .content(nullToEmpty(userMessage))
                .role(ROLE_USER)
                .model(null)
                .webSearch(false)
                .status(STATUS_COMPLETED)
                .tokenCount(0)
                .build());

        // 回答那条:正文为空串(失败时),状态说明这一轮到底怎么了
        messageMapper.insert(ChatMessageDO.builder()
                .chatUuid(chatUuid)
                .content(nullToEmpty(assistantAnswer))
                .role(ROLE_ASSISTANT)
                .model(model)
                .webSearch(webSearch)
                .status(status)
                .tokenCount(tokens)
                .build());

        // 计数用 SQL 累加,别在 Java 里「查出来 +1 再写回」(并发会丢更新)
        chatMapper.accumulate(chatUuid, 2, tokens, model, webSearch);
    }

    /**
     * 新建一个会话 —— 只建「会话头」,还没有任何消息。
     *
     * @param uuid    会话 uuid(调用方生成)
     * @param summary 会话摘要(首条提问的前若干字)
     */
    public void createSession(String uuid, String summary) {
        // ⚠️ model 列 NOT NULL,库里的默认值 'deepseek-chat' 是老默认值 —— 显式写配置的默认模型名
        insertChatRow(uuid, summary, defaultModelName);
    }

    /**
     * 确保 {@code t_chat} 里有这条会话 —— 顺便处理「软删过的会话又来对话」和并发首轮。
     */
    private void ensureChatRow(String chatUuid, String userMessage, String model) {
        ChatDO existing = chatMapper.selectByUuid(chatUuid);
        if (existing == null) {
            try {
                insertChatRow(chatUuid, summaryOf(userMessage), model);
                return;
            } catch (DuplicateKeyException e) {
                // 并发:同一个 chatId 的第一轮同时到了,另一个线程已经插进去过 → 重新读一次
                existing = chatMapper.selectByUuid(chatUuid);
                if (existing == null) {
                    throw e;
                }
            }
        }
        if (Boolean.TRUE.equals(existing.getDeleted())) {
            // 这个 chatId 之前被软删过,现在又用它对话 → 复活(消息还在,计数不用重置)
            chatMapper.reviveByUuid(chatUuid);
        }
    }

    /** 插一行 t_chat —— 新建会话和「首轮对话时补建会话头」共用这一处 */
    private void insertChatRow(String uuid, String summary, String model) {
        chatMapper.insert(ChatDO.builder()
                .uuid(uuid)
                .summary(summary)
                .model(model)
                .webSearch(false)
                .messageCount(0)
                .totalTokens(0)
                .deleted(false)
                .build());
    }

    /** 摘要 = 首条提问的前若干字;提问是空的就留空(列可空) */
    private static String summaryOf(String userMessage) {
        String summary = StringUtil.truncate(userMessage, SUMMARY_MAX_LENGTH);
        return summary.isEmpty() ? null : summary;
    }

    /**
     * 列出最近更新的会话(未删除)—— 会话列表的第一页。
     *
     * @param limit 最多返回多少条
     */
    public List<ChatDO> listChats(int limit) {
        return chatMapper.listLatestChats(limit);
    }

    /**
     * 列出<b>比游标更早更新</b>的会话 —— 会话列表的下一页。
     *
     * @param cursorTime 游标的时间锚点
     * @param cursorId   游标的次序锚点
     * @param limit      最多返回多少条
     */
    public List<ChatDO> listChatsBefore(Instant cursorTime, long cursorId, int limit) {
        // ⚠️ 用 OffsetDateTime 而不是 Instant 传给 JDBC:pgjdbc 对 Instant 的处理各版本不一,
        //    OffsetDateTime 明确映射成 timestamptz,不做任何时区转换。
        OffsetDateTime cursor = cursorTime.atOffset(ZoneOffset.UTC);
        return chatMapper.listChatsBefore(cursor, cursorId, limit);
    }

    /**
     * 某个会话的完整消息历史(按时间顺序)。
     *
     * @param chatUuid 会话 uuid
     */
    public List<ChatMessageDO> listMessages(String chatUuid) {
        return messageMapper.listByChatUuid(chatUuid);
    }

    /**
     * 取某个会话<b>最新</b>的若干条消息 —— 历史消息第一页。
     *
     * <p>⚠️ 返回的列表是<b>新的在前</b>(按发布时间倒序),要按「先问后答」展示的话
     * 得自己把<b>这一页</b>倒回来(见 {@code ChatServiceImpl})—— 整段历史倒过来没必要。
     *
     * @param chatUuid 会话 uuid
     * @param limit    最多取多少条
     */
    public List<ChatMessageDO> listLatestMessages(String chatUuid, int limit) {
        return messageMapper.listLatest(chatUuid, limit);
    }

    /**
     * 取某个会话里<b>比游标更早</b>的若干条消息 —— 历史消息的下一页。
     *
     * @param chatUuid   会话 uuid
     * @param cursorTime 游标的时间锚点
     * @param cursorId   游标的次序锚点
     * @param limit      最多取多少条
     */
    public List<ChatMessageDO> listMessagesBefore(String chatUuid, Instant cursorTime, long cursorId, int limit) {
        // ⚠️ 用 OffsetDateTime 而不是 Instant 传给 JDBC:pgjdbc 对 Instant 的处理各版本不一,
        //    OffsetDateTime 明确映射成 timestamptz,不做任何时区转换。
        OffsetDateTime cursor = cursorTime.atOffset(ZoneOffset.UTC);
        return messageMapper.listBefore(chatUuid, cursor, cursorId, limit);
    }

    /**
     * 这个会话是否存在<b>且没有被软删</b> —— 用来区分「没有这个会话」和「会话在、但还没发过问」。
     *
     * <p>⚠️ <b>软删的会话算「不存在」</b>:会话列表({@code /v13/chats})本来就不显示软删的会话,
     * 详情/历史接口也得跟它一致 —— 否则前端从列表点进去是好的,直接拿旧链接访问却能读到内容。
     * 消息本身还留在库里(软删只标记会话头),但接口不往外露。
     *
     * @param chatUuid 会话 uuid
     */
    public boolean exists(String chatUuid) {
        if (chatUuid == null || chatUuid.isBlank()) {
            return false;
        }
        return chatMapper.selectVisibleByUuid(chatUuid) != null;
    }

    /**
     * 重命名会话摘要 —— 只改 {@code t_chat.summary} 一列。
     *
     * <p>⚠️ <b>软删的会话改不了</b>(SQL 里带了 {@code deleted = false}):
     * 软删的会话在侧边栏已经看不见了,改了也没地方显示。
     *
     * @param id      会话主键
     * @param summary 新的摘要(调用方负责截到列宽以内)
     * @return true = 改到了;false = 会话不存在或已被软删
     */
    public boolean renameSummary(long id, String summary) {
        return chatMapper.renameSummaryById(id, summary) > 0;
    }

    /**
     * 彻底删除一个会话 —— <b>行和消息都没了</b>(消息靠外键级联一起删)。
     *
     * <p>⚠️ 和 {@link #softDelete(String)} 的区别,别用混:
     * <ul>
     *   <li>软删:标记 {@code deleted = true},行还在、消息还在,同一个 chatId 再来对话会被「复活」;</li>
     *   <li>彻底删除:物理删除,找不回来。</li>
     * </ul>
     *
     * @param chatUuid 会话 uuid
     * @return true = 删掉了;false = 没有这个会话
     */
    public boolean hardDelete(String chatUuid) {
        return chatMapper.hardDeleteByUuid(chatUuid) > 0;
    }

    /**
     * 软删一个会话(消息保留,靠外键级联删的是 t_chat 整行被删的情况)。
     *
     * @param chatUuid 会话 uuid
     * @return true = 确实删掉了;false = 本来就不存在或已经删过
     */
    public boolean softDelete(String chatUuid) {
        return chatMapper.softDeleteByUuid(chatUuid) > 0;
    }

    private static String nullToEmpty(String s) {
        return (s == null) ? "" : s;
    }
}
