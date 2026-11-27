package com.quanxiaoha.xiaohaairobot.service;

import com.quanxiaoha.xiaohaairobot.config.ChatModelRouter;
import com.quanxiaoha.xiaohaairobot.config.ChatModelRouter.Resolved;
import com.quanxiaoha.xiaohaairobot.config.SseProperties;
import com.quanxiaoha.xiaohaairobot.model.vo.customer.CustomerChatReqVO;
import com.quanxiaoha.xiaohaairobot.model.vo.customer.RagHitVO;
import com.quanxiaoha.xiaohaairobot.support.ChatContentSupport;
import com.quanxiaoha.xiaohaairobot.support.LogSupport;
import com.quanxiaoha.xiaohaairobot.support.SseChatSupport;
import lombok.extern.slf4j.Slf4j;
import org.springframework.ai.chat.messages.SystemMessage;
import org.springframework.ai.chat.messages.UserMessage;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.ai.chat.prompt.Prompt;
import org.springframework.stereotype.Service;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import java.util.List;

/**
 * AI 客服问答 —— 检索知识库 + 拿检索结果问模型。
 *
 * <p>⚠️ <b>这一轮是无状态的</b>:不接聊天记忆、不归档到 {@code t_chat}。
 * 每一问都独立检索、独立作答 —— 知识库问答本来就该「问一句答一句」,
 * 硬接上文的上下文反而容易跑偏(用户上一句问的是退款,这一句问的是课程,接起来反而乱)。
 */
@Service
@Slf4j
public class CustomerChatService {

    /** 客服角色的系统提示词 */
    private static final String SYSTEM_PROMPT = """
            你是小哈AI机器人公司的智能客服，负责回答用户关于【实战专栏课程】的问题。

            回答规则：
            1. 优先依据「知识库内容」作答，并且只使用知识库里出现过的信息；
            2. 知识库里没有的信息，明确说「这个我这边暂时没有查到，建议联系人工客服」，
               不要根据常识推测、不要编造课程信息；
            3. 回答简洁，用中文口语化表达，必要时分点列出；
            4. 不要暴露「知识库」「切片」「向量」这些内部说法，
               就当成自己本来就知道这些信息一样回答。
            """;

    /** 检索服务 */
    private final RagService ragService;

    /** 模型路由(把 ?model= 解析成 provider + 模型) */
    private final ChatModelRouter router;

    /** SSE 配置 */
    private final SseProperties sseProps;

    public CustomerChatService(RagService ragService, ChatModelRouter router, SseProperties sseProps) {
        this.ragService = ragService;
        this.router = router;
        this.sseProps = sseProps;
    }

    /**
     * 提问 —— SSE 流式返回答案。
     *
     * @param req 提问
     * @return 已经开跑的 emitter
     */
    public SseEmitter chat(CustomerChatReqVO req) {
        String question = req.getQuestion();

        // ── 1. 检索知识库 ───────────────────────────────────────
        List<RagHitVO> hits = ragService.search(question, req.getKbId(),
                (req.getTopK() == null) ? 0 : req.getTopK());

        // ── 2. 拼上下文 ─────────────────────────────────────────
        String context = ragService.buildContext(hits);
        String userMessage = context.isEmpty()
                // ⚠️ 一条都没检索到:别硬塞「知识库里没有相关内容」这种话 ——
                //    直接让模型按自己的话术回答,免得它一本正经地说「知识库是空的」。
                ? question
                : context + "\n用户的问题：" + question;

        Resolved resolved = router.resolve(req.getModel());
        ChatModel chatModel = router.chatModelOf(resolved);
        log.info("[customer-chat] provider={} model={} 命中 {} 条,question='{}'",
                resolved.provider(), resolved.model(), hits.size(), LogSupport.abbr(question));

        // ── 3. 流式输出 ─────────────────────────────────────────
        Prompt prompt = new Prompt(new SystemMessage(SYSTEM_PROMPT), new UserMessage(userMessage));
        return SseChatSupport.stream(chatModel, prompt, sseProps.getTimeoutMs(),
                answer -> log.info("[customer-chat] 回答完成,{} 字", answer.length()),
                reason -> log.warn("[customer-chat] 没有正文输出,finishReason={} → {}",
                        reason, ChatContentSupport.emptyAnswerTip(reason)));
    }
}
