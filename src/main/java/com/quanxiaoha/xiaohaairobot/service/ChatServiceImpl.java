package com.quanxiaoha.xiaohaairobot.service;

import cn.hutool.core.util.StrUtil;
import com.quanxiaoha.xiaohaairobot.config.ChatMemoryOperations;
import com.quanxiaoha.xiaohaairobot.domain.dos.ChatDO;
import com.quanxiaoha.xiaohaairobot.domain.dos.ChatMessageDO;
import com.quanxiaoha.xiaohaairobot.enums.ResponseCodeEnum;
import com.quanxiaoha.xiaohaairobot.exception.BizException;
import com.quanxiaoha.xiaohaairobot.model.vo.chat.DeleteChatReqVO;
import com.quanxiaoha.xiaohaairobot.model.vo.chat.DeleteChatRspVO;
import com.quanxiaoha.xiaohaairobot.model.vo.chat.FindChatHistoryMessageReqVO;
import com.quanxiaoha.xiaohaairobot.model.vo.chat.FindChatHistoryMessageRspVO;
import com.quanxiaoha.xiaohaairobot.model.vo.chat.FindChatListReqVO;
import com.quanxiaoha.xiaohaairobot.model.vo.chat.FindChatListRspVO;
import com.quanxiaoha.xiaohaairobot.model.vo.chat.NewChatReqVO;
import com.quanxiaoha.xiaohaairobot.model.vo.chat.NewChatRspVO;
import com.quanxiaoha.xiaohaairobot.model.vo.chat.RenameChatReqVO;
import com.quanxiaoha.xiaohaairobot.model.vo.chat.RenameChatRspVO;
import com.quanxiaoha.xiaohaairobot.utils.CursorResponse;
import com.quanxiaoha.xiaohaairobot.utils.CursorUtil;
import com.quanxiaoha.xiaohaairobot.utils.StringUtil;
import lombok.extern.slf4j.Slf4j;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.UUID;

/**
 * 对话业务实现 —— 「新建对话」只做三件事:发一个 uuid、算一个摘要、把会话头写进 {@code t_chat};
 * 真正的那一轮问答还是走聊天接口({@code /v2/ai/**}),那边把消息归档到同一个 uuid 下。
 *
 * <p>「历史消息」也归这里:读的是 PostgreSQL 的完整留档(不是 Cassandra 那个滑动窗口)。
 */
@Service
@Slf4j
public class ChatServiceImpl implements ChatService {

    /** 会话归档服务 —— 会话头的写入复用它,别在这儿另写一份插入逻辑 */
    private final ChatSessionService sessionService;

    /** 聊天记忆操作层(Cassandra)—— 删对话时要把记忆窗口一起清掉 */
    private final ChatMemoryOperations memoryOps;

    public ChatServiceImpl(ChatSessionService sessionService, ChatMemoryOperations memoryOps) {
        this.sessionService = sessionService;
        this.memoryOps = memoryOps;
    }

    @Override
    public NewChatRspVO newChat(NewChatReqVO newChatReqVO) {
        String uuid = UUID.randomUUID().toString();
        String summary = StringUtil.truncate(newChatReqVO.getMessage(), ChatSessionService.SUMMARY_MAX_LENGTH);

        // ⚠️ 只写会话头,不写这条提问 —— 提问是聊天接口归档时写的,两处都写历史里就重复了
        sessionService.createSession(uuid, summary);

        log.info("[chat] 新建对话 uuid={} summary={}", uuid, summary);

        return NewChatRspVO.builder()
                .uuid(uuid)
                .summary(summary)
                .build();
    }

    /**
     * 查询对话的历史消息(游标分页)。
     *
     * <p>处理链路:解游标 → 查一页(多取一条判断还有没有) → 本页摆正 → DO 转 VO → 套响应信封。
     *
     * @param req 入参(对话 ID + 每页条数 + 游标)
     */
    @Override
    public CursorResponse<FindChatHistoryMessageRspVO> findChatHistoryMessages(FindChatHistoryMessageReqVO req) {
        // 对话 ID:去掉首尾空白 —— 客户端复制粘贴很容易带上
        String chatId = StrUtil.trim(req.getChatId());
        int size = req.sizeOrDefault();

        // ⚠️ 先确认会话「存在且没被软删」,再查消息。
        //    软删的会话不该还能读到历史 —— 会话列表里本来就看不到它,
        //    拿着旧链接却能读出来,等于软删没起作用。
        //    (这一步是唯一的多余查询:chat_uuid 走唯一索引,一次索引查找而已。)
        if (!sessionService.exists(chatId)) {
            throw new BizException(ResponseCodeEnum.CHAT_NOT_FOUND, HttpStatus.NOT_FOUND);
        }

        // 游标:没传 = 拿最新的一页;传了 = 拿比它更早的一页
        CursorUtil.Anchor anchor = decodeCursor(req.getCursor());

        // ⚠️ 多取一条:多出来的那条说明「还有更早的」,不用再查一次 COUNT
        int limit = size + 1;
        List<ChatMessageDO> rows = (anchor == null)
                ? sessionService.listLatestMessages(chatId, limit)
                : sessionService.listMessagesBefore(chatId, anchor.sortKey(), anchor.id(), limit);

        // 还有更早的消息吗
        boolean hasMore = rows.size() > size;
        if (hasMore) {
            rows = rows.subList(0, size);
        }

        // ⚠️ 本页摆正:数据库给的是「新的在前」,前端要的是「先问后答」。
        //    复制一份再倒序 —— 别直接 reverse(rows),那是查询结果自己的列表。
        List<ChatMessageDO> ordered = new ArrayList<>(rows);
        Collections.reverse(ordered);

        // DO 转 VO
        List<FindChatHistoryMessageRspVO> vos = ordered.stream()
                .map(FindChatHistoryMessageRspVO::of)
                .toList();

        // 下一游标 = 本页<b>最老</b>的那一条(rows 是倒序,最后一条就是它)
        // ⚠️ 锚点必须是「这一行的 (create_time, id)」:下一页要的是「严格比它早」的,
        //    差一个 id 就会漏掉同一时刻的兄弟消息(同一轮问答的两条时间戳完全相同)。
        String nextCursor = null;
        if (hasMore) {
            ChatMessageDO oldest = rows.get(rows.size() - 1);
            nextCursor = CursorUtil.encode(oldest.getCreateTime(), oldest.getId());
        }

        log.info("[chat] 查历史消息 chatId={} size={} 返回 {} 条 hasMore={} 游标={}",
                chatId, size, vos.size(), hasMore, (nextCursor == null) ? "无" : "有");

        return CursorResponse.of(vos, size, hasMore, nextCursor);
    }

    /**
     * 解游标 —— 非法游标直接 400。
     *
     * <p>⚠️ <b>不能当成「没传游标」处理</b>:那会让前端拿到最新的一页却以为是下一页,
     * 历史消息直接重复。宁可报错让前端重新从第一页开始。
     */
    private static CursorUtil.Anchor decodeCursor(String cursor) {
        if (StrUtil.isBlank(cursor)) {
            return null;
        }
        try {
            return CursorUtil.decode(cursor);
        } catch (IllegalArgumentException e) {
            throw new BizException(ResponseCodeEnum.CURSOR_INVALID, HttpStatus.BAD_REQUEST);
        }
    }

    /**
     * 查询历史对话列表(游标分页,按更新时间倒序)—— 侧边栏用。
     *
     * <p>⚠️ <b>会话列表的排序键是「可变的」</b>(update_time):用户跟某个会话聊完一轮,
     * 那个会话就会跳到列表最前面。这是业务本身要的(最近聊的排最前),
     * 但也意味着「翻页过程中列表会变」:正在往下翻的时候某个会话被更新了,
     * 它会从游标前面挪走,这一趟翻页就看不到它了 —— 它出现在列表最前面,这是对的。
     * 消息历史那边不存在这个问题(消息只追加,不改时间)。
     *
     * @param req 入参(每页条数 + 游标)
     */
    @Override
    public CursorResponse<FindChatListRspVO> findChatList(FindChatListReqVO req) {
        // ⚠️ 请求体可以是空的(这个接口没有必填项)—— 控制器用 required=false 放它进来
        FindChatListReqVO query = (req == null) ? new FindChatListReqVO() : req;
        int size = query.sizeOrDefault();
        CursorUtil.Anchor anchor = decodeCursor(query.getCursor());

        // ⚠️ 多取一条:多出来的那条说明「还有更早的」,不用再查一次 COUNT
        int limit = size + 1;
        List<ChatDO> chats = (anchor == null)
                ? sessionService.listChats(limit)
                : sessionService.listChatsBefore(anchor.sortKey(), anchor.id(), limit);

        boolean hasMore = chats.size() > size;
        if (hasMore) {
            chats = chats.subList(0, size);
        }

        List<FindChatListRspVO> vos = chats.stream().map(FindChatListRspVO::of).toList();

        // 下一游标 = 本页<b>最旧</b>的那一个(列表按更新时间倒序,最后一个就是它)
        String nextCursor = null;
        if (hasMore) {
            ChatDO oldest = chats.get(chats.size() - 1);
            nextCursor = CursorUtil.encode(oldest.getUpdateTime(), oldest.getId());
        }

        log.info("[chat] 查历史对话列表 size={} 返回 {} 个 hasMore={}", size, vos.size(), hasMore);

        return CursorResponse.of(vos, size, hasMore, nextCursor);
    }

    /**
     * 重命名对话摘要 —— 用户在左侧边栏给会话改标题。
     *
     * <p><b>三步</b>:截断摘要(列宽以内) → 改库 → 回带实际入库的值。
     *
     * @param req 入参(会话 ID + 新摘要)
     */
    @Override
    public RenameChatRspVO renameChatSummary(RenameChatReqVO req) {
        Long chatId = req.getId();

        // ⚠️ 摘要必须截到列宽以内:t_chat.summary 是 varchar(60),超了直接报
        //    "value too long for type character varying(60)" —— 那是 500,不是 400。
        //    截断规则只有 StringUtil#truncate 一处(别在这儿另写一套)。
        String summary = StringUtil.truncate(req.getSummary(), ChatSessionService.SUMMARY_MAX_LENGTH);
        // 全是空白的情况(truncate 会把它变成空串):标题不能是空的
        if (summary.isEmpty()) {
            throw new BizException(ResponseCodeEnum.PARAM_NOT_VALID);
        }

        // ⚠️ 影响行数为 0 = 会话不存在**或者已被软删** —— 两种情况对用户是一回事(改不了),
        //    统一按「会话不存在」404 返回(和查历史、软删的接口口径一致)。
        if (!sessionService.renameSummary(chatId, summary)) {
            throw new BizException(ResponseCodeEnum.CHAT_NOT_FOUND, HttpStatus.NOT_FOUND);
        }

        log.info("[chat] 重命名摘要 id={} summary={}", chatId, summary);

        // ⚠️ 回带「实际入库的值」,不是用户输入的原文:超长的标题被截断了,
        //    前端拿原文刷新本地标题,刷新页面后标题会变短,看着像丢字。
        return RenameChatRspVO.builder()
                .id(chatId)
                .summary(summary)
                .build();
    }

    /**
     * 删除对话 —— 用户在左侧边栏把某个会话删掉。
     *
     * <p><b>删两处</b>:PostgreSQL 的会话头 + 消息(靠外键级联)、Cassandra 的记忆窗口。
     * 只删前者的话,模型下一轮还看得见这个对话的内容,{@code GET /v2/ai/chats/{uuid}} 也照样能读出来 ——
     * 那不叫删除。
     *
     * @param req 入参(会话 UUID)
     */
    @Override
    public DeleteChatRspVO deleteChat(DeleteChatReqVO req) {
        // uuid 去掉首尾空白 —— 客户端复制粘贴很容易带上
        String uuid = StrUtil.trim(req.getUuid());

        // ⚠️ 彻底删除:t_chat 的行没了,它下面的消息由外键级联一起删
        //    (fk_chat_message_chat ON DELETE CASCADE,见 ChatMapper#hardDeleteByUuid)
        //    影响行数为 0 = 没有这个会话 → 404(和查历史、软删的口径一致)
        if (!sessionService.hardDelete(uuid)) {
            throw new BizException(ResponseCodeEnum.CHAT_NOT_FOUND, HttpStatus.NOT_FOUND);
        }

        // ⚠️ Cassandra 里的记忆窗口也得清 —— 那才是「模型看到的近场记忆」。
        //    清不掉只记 WARN:数据在 PostgreSQL 里已经删掉了,这时再报错也回不滚,
        //    而且不该把用户的删除请求打成失败(残留的窗口最坏结果是「同一 chatId 再对话时上下文还在」)。
        try {
            memoryOps.deleteByConversationId(uuid);
        } catch (Exception e) {
            log.warn("[chat] 删除会话 {} 时清记忆窗口失败(数据已删,记忆残留): {}", uuid, e.getMessage());
        }

        log.info("[chat] 删除对话 uuid={}", uuid);

        return DeleteChatRspVO.builder()
                .uuid(uuid)
                .deleted(true)
                .build();
    }
}
