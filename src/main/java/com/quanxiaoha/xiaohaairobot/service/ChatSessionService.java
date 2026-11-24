package com.quanxiaoha.xiaohaairobot.service;

import com.quanxiaoha.xiaohaairobot.domain.dos.ChatDO;
import com.quanxiaoha.xiaohaairobot.domain.dos.ChatMessageDO;
import com.quanxiaoha.xiaohaairobot.domain.mapper.ChatMapper;
import com.quanxiaoha.xiaohaairobot.domain.mapper.ChatMessageMapper;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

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

    /** 摘要最长多少字 —— 太长的提问当摘要没意义 */
    private static final int SUMMARY_MAX_LENGTH = 200;

    private final ChatMapper chatMapper;
    private final ChatMessageMapper messageMapper;

    public ChatSessionService(ChatMapper chatMapper, ChatMessageMapper messageMapper) {
        this.chatMapper = chatMapper;
        this.messageMapper = messageMapper;
    }

    /**
     * 一轮对话的元信息 —— 模型名和 token 用量。
     *
     * @param model       产出这条回答的模型 ID(拿不到可以为 null)
     * @param totalTokens 本轮消耗的 token 总数(拿不到可以为 null)
     */
    public record TurnMeta(String model, Integer totalTokens) {

        /** 空的元信息 —— 拿不到模型名 / token 时用 */
        public static TurnMeta empty() {
            return new TurnMeta(null, null);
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

        ensureChatRow(chatUuid, userMessage, model);

        // 提问那条:模型名留 null(它不是模型产出的),token 记 0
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
                .webSearch(false)
                .status(status)
                .tokenCount(tokens)
                .build());

        // 计数用 SQL 累加,别在 Java 里「查出来 +1 再写回」(并发会丢更新)
        chatMapper.accumulate(chatUuid, 2, tokens, model);
    }

    /**
     * 确保 {@code t_chat} 里有这条会话 —— 顺便处理「软删过的会话又来对话」和并发首轮。
     */
    private void ensureChatRow(String chatUuid, String userMessage, String model) {
        ChatDO existing = chatMapper.selectByUuid(chatUuid);
        if (existing == null) {
            try {
                chatMapper.insert(ChatDO.builder()
                        .uuid(chatUuid)
                        // 摘要取首条提问的前若干字(和数据库里已有的样本一致)
                        .summary(abbreviate(userMessage, SUMMARY_MAX_LENGTH))
                        .model(model)
                        .webSearch(false)
                        .messageCount(0)
                        .totalTokens(0)
                        .deleted(false)
                        .build());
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

    /**
     * 列出最近更新的会话(未删除)—— 会话列表用。
     *
     * @param limit 最多返回多少条
     */
    public List<ChatDO> listRecent(int limit) {
        return chatMapper.listRecent(limit);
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

    /** 截断成摘要:超长就截掉尾巴,加省略号。 */
    private static String abbreviate(String text, int max) {
        if (text == null || text.isBlank()) {
            return null;
        }
        String trimmed = text.strip();
        if (trimmed.length() <= max) {
            return trimmed;
        }
        return trimmed.substring(0, max) + "…";
    }
}
