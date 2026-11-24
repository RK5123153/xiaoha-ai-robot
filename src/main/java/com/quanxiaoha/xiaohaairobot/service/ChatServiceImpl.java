package com.quanxiaoha.xiaohaairobot.service;

import com.quanxiaoha.xiaohaairobot.model.vo.chat.NewChatReqVO;
import com.quanxiaoha.xiaohaairobot.model.vo.chat.NewChatRspVO;
import com.quanxiaoha.xiaohaairobot.utils.StringUtil;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

import java.util.UUID;

/**
 * 对话业务实现。
 *
 * <p>「新建对话」做的事很轻:发一个 uuid、算一个摘要、把会话头写进 {@code t_chat}。
 * 真正的那一轮问答还是走聊天接口({@code /v2/ai/**}),那边会把消息归档到同一个 uuid 下。
 */
@Service
@Slf4j
public class ChatServiceImpl implements ChatService {

    /** 会话归档服务 —— 会话头的写入复用它,别在这儿另写一份插入逻辑 */
    private final ChatSessionService sessionService;

    public ChatServiceImpl(ChatSessionService sessionService) {
        this.sessionService = sessionService;
    }

    @Override
    public NewChatRspVO newChat(NewChatReqVO newChatReqVO) {
        // 用户发送的消息
        String message = newChatReqVO.getMessage();

        // 生成对话 UUID —— 全局唯一,前端拿它当 chatId 传给聊天接口
        String uuid = UUID.randomUUID().toString();

        // 截取用户发送的消息,作为对话摘要(和归档时算摘要的规则一致)
        String summary = StringUtil.truncate(message, ChatSessionService.SUMMARY_MAX_LENGTH);

        // 只写会话头,不写这条提问 —— 提问是聊天接口归档时写的,两处都写就重复了
        sessionService.createSession(uuid, summary);

        log.info("[chat] 新建对话 uuid={} summary={}", uuid, summary);

        // 将摘要、UUID 返回给前端
        return NewChatRspVO.builder()
                .uuid(uuid)
                .summary(summary)
                .build();
    }
}
