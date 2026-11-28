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
import java.util.ArrayList;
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
 * 由调用方({@code ChatTurnRecorder#record})兜住异常并记 WARN。
 */
@Service
public class ChatSessionService {

    /** 角色:用户提问 */
    public static final String ROLE_USER = "user";
    /** 角色:助手回答 */
    public static final String ROLE_ASSISTANT = "assistant";

    /** 会话场景:普通聊天 —— 侧边栏「历史对话」列的就是这一类 */
    public static final String SCENE_CHAT = "chat";
    /**
     * 会话场景:AI 客服 —— 表上预留的取值。
     *
     * <p>客服问答那条路径是无状态的(不归档到 {@code t_chat},见 {@code CustomerChatService}),
     * 所以这个值目前只有测试在用。
     */
    public static final String SCENE_CUSTOMER_SERVICE = "customer_service";

    /** 状态:本轮正常完成 */
    public static final String STATUS_COMPLETED = "completed";
    /** 状态:模型没吐出正文(思考链吃光 max_tokens,或流被掐断) */
    public static final String STATUS_INTERRUPTED = "interrupted";
    /** 状态:调用出错(上游报错 / 连接断了) */
    public static final String STATUS_ERROR = "error";

    /**
     * 摘要最长多少字 —— 别调大:{@code t_chat.summary} 是 {@code varchar(60)},超了插入会报错。
     *
     * <p>而归档失败是<b>静默</b>的(见 {@code ChatTurnRecorder#record}:只记一条 WARN),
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
     * 归档一轮对话:会话头 + 两条消息(提问 + 回答)—— <b>不带思考链</b>。
     *
     * <p>没有推理模型的轮次走这个重载。
     *
     * @param chatUuid       会话 uuid(= 前端传的 chatId)
     * @param userMessage    用户提问
     * @param assistantAnswer 助手回答(失败时传空串)
     * @param meta           模型名 / token 用量
     * @param status         本轮状态(见 STATUS_* 常量)
     */
    public void record(String chatUuid, String userMessage, String assistantAnswer,
                       TurnMeta meta, String status) {
        record(chatUuid, userMessage, assistantAnswer, meta, status, null);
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
     * @param reasoning      思考链全文(没有推理模型时是 null)—— 存在回答那条消息上
     */
    @Transactional(rollbackFor = Exception.class)
    public void record(String chatUuid, String userMessage, String assistantAnswer,
                       TurnMeta meta, String status, String reasoning) {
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
                .reasoning(null)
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
                // 思考链只挂在这条上:前端刷新页面后还能看到当时的思考过程
                .reasoning((reasoning == null || reasoning.isBlank()) ? null : reasoning)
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
                // ⚠️ scene 显式写,不靠数据库默认值兜底:场景错了会话列表就串了
                .scene(SCENE_CHAT)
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
     * <p>只列<b>普通聊天</b>(scene=chat)的会话:AI 客服那些是另一个场景,不该混在侧边栏里。
     *
     * @param limit 最多返回多少条
     */
    public List<ChatDO> listChats(int limit) {
        return chatMapper.listLatestChats(SCENE_CHAT, limit);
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
        return chatMapper.listChatsBefore(SCENE_CHAT, cursor, cursorId, limit);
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
        // 同上:用 OffsetDateTime 传给 JDBC(理由见 listChatsBefore)
        OffsetDateTime cursor = cursorTime.atOffset(ZoneOffset.UTC);
        return messageMapper.listBefore(chatUuid, cursor, cursorId, limit);
    }

    /**
     * 某个会话一共多少<b>轮</b> —— 一轮 = 一条 user 提问 + 一条 assistant 回答。
     *
     * <p>前端分页加载历史消息时用它把「第几轮」算准:前端只装得下最新的一页,
     * 不知道这个会话一共多少轮,而「第 k 轮」必须是从<b>会话开头</b>数起的
     * (反馈上报拿它当定位标识,见 {@code /v2/ai/feedback})。
     *
     * @param chatUuid 会话 uuid
     * @return 轮数;会话不存在时是 0
     */
    public long countTurns(String chatUuid) {
        if (chatUuid == null || chatUuid.isBlank()) {
            return 0L;
        }
        return messageMapper.countTurnsByChatUuid(chatUuid);
    }

    /**
     * 这个会话是否存在<b>且没有被软删</b> —— 用来区分「没有这个会话」和「会话在、但还没发过问」。
     *
     * <p>⚠️ <b>软删的会话算「不存在」</b>:会话列表({@code POST /chat/list})本来就不显示软删的会话,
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
     * 归档里「最后一轮」的样子 —— 回滚之前先看一眼,<b>不改任何数据</b>。
     *
     * @param exists    归档里到底有没有消息
     * @param completed 最后一轮是不是<b>成功</b>的那一轮
     * @param question  最后一轮的提问原文(认不出来时是 null)
     */
    public record LastTurnView(boolean exists, boolean completed, String question) {
    }

    /**
     * 只读地看一眼归档里的最后一轮 —— 不删任何东西。
     *
     * <p>⚠️ <b>这是「记忆窗口 + 归档」两处一起回滚时的对账依据</b>。
     * 两处收录的范围<b>不一样</b>:
     * <ul>
     *   <li>记忆窗口({@code CassandraMemoryStore#store})<b>只收成功的轮次</b>;</li>
     *   <li>归档({@code PostgresArchiveStore})<b>三种结局都收</b>(完成 / 没正文 / 出错)。</li>
     * </ul>
     * 所以「归档的最后一轮」和「记忆窗口的最后一轮」<b>未必是同一轮</b>:
     * 最后一轮失败时(模型超时、思考链吃光 max_tokens、上游 500),
     * 归档里有这一轮,记忆窗口里<b>压根没有</b>。
     * 这时候再按「退最后一轮」去退记忆,退掉的是<b>上一轮</b> ——
     * 模型凭空丢掉一段上下文,而用户只看到「重新生成没生效」。
     *
     * @param chatUuid 会话 uuid
     * @return 最后一轮的样子
     */
    public LastTurnView peekLastTurn(String chatUuid) {
        TurnPlan plan = planLastTurn(chatUuid);
        return new LastTurnView(plan.exists(), plan.completed(), plan.question());
    }

    /**
     * 回滚归档里的最后一轮 —— 前端「重新生成」的前置动作。
     *
     * <p>⚠️ <b>为什么归档也要回滚</b>：「重新生成」是把上一版答案<b>换掉</b>,
     * 不是「再问一遍」。记忆窗口(Cassandra)回滚了、归档(这儿)不回滚的话:
     * <ul>
     *   <li>模型看不到旧答案(记忆窗口干净了)→ 重新生成确实是「换一个答案」,这部分对;</li>
     *   <li>但历史接口({@code /v13/chats/{uuid}})读的是<b>归档</b> → 用户刷新页面会看到
     *       「提问 + 旧答案 + 同样的提问 + 新答案」—— 同一个问题问了两遍。</li>
     * </ul>
     * 两边必须一起回滚,归档才和「用户眼前看到的那一版」一致。
     *
     * <p>删哪几条:最后一条是 assistant → 连同它前面那条 user 一起删;
     * 最后一条不是 assistant(只有一条孤零零的提问)→ 只删它自己。
     *
     * @param chatUuid 会话 uuid
     * @return 删掉的消息条数(0 = 本来就没有可删的)
     */
    @Transactional(rollbackFor = Exception.class)
    public int deleteLastTurn(String chatUuid) {
        TurnPlan plan = planLastTurn(chatUuid);
        if (!plan.exists()) {
            return 0;
        }
        messageMapper.deleteByIdsInChat(chatUuid, plan.ids());
        // 计数要跟着退回去,不然会话头显示的消息数会一直涨
        chatMapper.rewindCounts(chatUuid, -plan.ids().size(), -plan.tokens());
        return plan.ids().size();
    }

    /**
     * 最后一轮的「拆除方案」—— {@link #peekLastTurn} 和 {@link #deleteLastTurn} 共用同一套判断,
     * 免得「看一眼」和「真删」算出两个不一样的结果。
     *
     * @param exists    归档里有没有消息
     * @param completed 最后一轮是不是成功的那一轮
     * @param question  最后一轮的提问原文
     * @param ids       要删的消息 id
     * @param tokens    要退回去的 token 数
     */
    private record TurnPlan(boolean exists, boolean completed, String question,
                            List<Long> ids, int tokens) {
    }

    /**
     * 算出「归档里最后一轮该怎么拆」—— 只读。
     *
     * <p>⚠️ 「completed」的判定看的是<b>最后那条 assistant 的 status</b>:
     * 归档里失败的那一轮也会留痕(user + 一条正文为空、status=error/interrupted 的 assistant),
     * 而记忆窗口不收这种轮次 —— 两边就是在这儿分岔的。
     */
    private TurnPlan planLastTurn(String chatUuid) {
        if (chatUuid == null || chatUuid.isBlank()) {
            return new TurnPlan(false, false, null, List.of(), 0);
        }
        // listLatest 是「新的在前」→ tail.get(0) 就是最后一条
        List<ChatMessageDO> tail = messageMapper.listLatest(chatUuid, 2);
        if (tail.isEmpty()) {
            return new TurnPlan(false, false, null, List.of(), 0);
        }
        List<Long> ids = new ArrayList<>(2);
        int tokens = 0;
        ChatMessageDO last = tail.get(0);
        ids.add(last.getId());
        tokens += nullToZero(last.getTokenCount());
        String question = null;
        // 最后一条是回答 → 连同它前面那条提问一起删(那一轮整体作废)
        if (ROLE_ASSISTANT.equals(last.getRole()) && tail.size() > 1) {
            ChatMessageDO prev = tail.get(1);
            if (ROLE_USER.equals(prev.getRole())) {
                ids.add(prev.getId());
                tokens += nullToZero(prev.getTokenCount());
                question = prev.getContent();
            }
        }
        if (question == null && ROLE_USER.equals(last.getRole())) {
            // 孤零零一条提问(没有回答)—— 它自己就是这一轮的问句
            question = last.getContent();
        }
        // ⚠️ 只有「最后一条是 assistant 且它是成功轮次」才算 completed:
        // 失败轮次在记忆窗口里压根不存在,拿它去对账会退错一轮
        boolean completed = ROLE_ASSISTANT.equals(last.getRole())
                && STATUS_COMPLETED.equals(last.getStatus());
        return new TurnPlan(true, completed, question, ids, tokens);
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

    /** token 计数拿不到时按 0 算 —— 别让一条脏数据把回滚的计数带歪 */
    private static int nullToZero(Integer n) {
        return (n == null) ? 0 : n;
    }
}
