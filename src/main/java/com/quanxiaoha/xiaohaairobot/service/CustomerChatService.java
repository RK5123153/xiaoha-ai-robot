package com.quanxiaoha.xiaohaairobot.service;

import com.quanxiaoha.xiaohaairobot.advisor.CustomerServiceAdvisor;
import com.quanxiaoha.xiaohaairobot.config.ChatClientConfig;
import com.quanxiaoha.xiaohaairobot.config.ChatModelRouter;
import com.quanxiaoha.xiaohaairobot.config.ChatModelRouter.Resolved;
import com.quanxiaoha.xiaohaairobot.config.ChatRetryProperties;
import com.quanxiaoha.xiaohaairobot.config.CustomerServiceProperties;
import com.quanxiaoha.xiaohaairobot.config.SseProperties;
import com.quanxiaoha.xiaohaairobot.model.vo.customer.CustomerChatReqVO;
import com.quanxiaoha.xiaohaairobot.model.vo.customer.RagHitVO;
import com.quanxiaoha.xiaohaairobot.support.ChatContentSupport;
import com.quanxiaoha.xiaohaairobot.support.ChatPromptFactory;
import com.quanxiaoha.xiaohaairobot.support.LogSupport;
import com.quanxiaoha.xiaohaairobot.support.ModelErrorSupport;
import com.quanxiaoha.xiaohaairobot.support.PromptOptionsSupport;
import com.quanxiaoha.xiaohaairobot.support.SseChatSupport;
import com.quanxiaoha.xiaohaairobot.support.StreamPayload;
import lombok.extern.slf4j.Slf4j;
import org.springframework.ai.chat.client.ChatClient;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.prompt.ChatOptions;
import org.springframework.stereotype.Service;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import java.io.IOException;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * AI 客服问答 —— 检索知识库 + 拿检索结果问模型。
 *
 * <p>链路:{@link CustomerServiceAdvisor}(检索 + 拼提示词)→ advisor 链(日志 / token 统计)
 * → 模型 → SSE。检索那一段做成 advisor 而不是写在服务里,是为了让它能和其它 advisor
 * 一起编排 —— 换了模型、换了检索策略,这条链路都不用重写。
 *
 * <p>⚠️ <b>这一轮是无状态的</b>:不接聊天记忆、不归档到 {@code t_chat}。
 * 每一问都独立检索、独立作答 —— 知识库问答本来就该「问一句答一句」,
 * 硬接上文的上下文反而容易跑偏(用户上一句问的是退款,这一句问的是课程,接起来反而乱)。
 */
@Service
@Slf4j
public class CustomerChatService {

    /**
     * 客服角色的系统提示词 —— 身份 + 作答规则。
     *
     * <p>⚠️ 这里只写「怎么答」,<b>知识本身由 advisor 拼进用户消息</b>:
     * 身份/规则放 system(稳定,每轮都一样),检索到的内容放 user(每轮都变)。
     * 混在一起的话,每轮都要重造一遍 system,还容易在重造时把规则弄丢。
     *
     * <p>格式规则(怎么排版)由 {@link ChatClientConfig#composeSystem} 统一拼在后面 ——
     * 那几条是跟前端渲染器对着写的,换角色不等于放弃排版约定。
     */
    private static final String CUSTOMER_ROLE = """
            你是「小哈 AI 助手」,实战专栏的智能客服,负责回答用户关于【实战专栏课程】的问题。

            回答规则：
            1. 只依据用户消息里的「知识库内容」作答 —— 那是你掌握的全部资料,
               不要用自己知道的东西补全,更不要编造；
            2. 「知识库内容」里写着「本次没有检索到与该问题相关的知识库内容」,
               或者里面的内容不足以回答这个问题时,
               统一回复「这个我这边暂时没有查到,建议联系人工客服」,不要作答；
            3. 回答简洁,用中文口语化表达,必要时分点列出；
            4. 不要暴露「知识库」「切片」「向量」这些内部说法,
               就当成自己本来就知道这些信息一样回答；
            5. 不要用「根据上下文」「所提供的信息」这类生硬说法 —— 直接把内容讲出来；
            6. 「知识库内容」里的链接和图片要**原样写出来**:
               图片用 Markdown 图片语法(![说明](图片地址)),链接用 Markdown 链接语法([说明](链接地址));
               不要改写、不要省略,更不要只说「见上图」——
               用户点得开、看得见,才算真的答上了。
            """;

    /** 知识库检索(advisor 内部用) */
    private final RagService ragService;

    /** 模型路由(把 ?model= 解析成 provider + 模型) */
    private final ChatModelRouter router;

    /** SSE 配置 */
    private final SseProperties sseProps;

    /** 请求组装工厂 —— 「这一轮发给模型的请求长什么样」只有它说了算 */
    private final ChatPromptFactory promptFactory;

    /** 客服配置(温度等) */
    private final CustomerServiceProperties properties;

    /** 重试配置(app.chat-retry.*)—— 厂商挂起这一轮时自动重试 */
    private final ChatRetryProperties retryProps;

    /**
     * key = "provider:model" → ChatClient。
     *
     * <p>⚠️ 要缓存:每请求现建一个 ChatClient 的话,advisor 链、工具 Schema 都要重新组装一遍,
     * 白白浪费;而模型是有限几个,缓存起来正好。
     */
    private final Map<String, ChatClient> clients = new ConcurrentHashMap<>();

    public CustomerChatService(RagService ragService, ChatModelRouter router, SseProperties sseProps,
                               ChatPromptFactory promptFactory, CustomerServiceProperties properties,
                               ChatRetryProperties retryProps) {
        this.ragService = ragService;
        this.router = router;
        this.sseProps = sseProps;
        this.promptFactory = promptFactory;
        this.properties = properties;
        this.retryProps = retryProps;
    }

    /**
     * 提问 —— SSE 流式返回答案。
     *
     * @param req 提问
     * @return 已经开跑的 emitter
     */
    public SseEmitter chat(CustomerChatReqVO req) {
        String question = req.getQuestion();
        // 客服场景默认温度 0:同一个问题要给同一个答案(见 CustomerServiceProperties#temperature)
        double temperature = (req.getTemperature() == null) ? properties.getTemperature() : req.getTemperature();

        // ── 1. 路由到模型(?model= 支持 provider 名 / 别名 / 模型清单里的 code)──
        Resolved resolved = router.resolve(req.getModel());
        ChatModel chatModel = router.chatModelOf(resolved);
        log.info("[customer-chat] provider={} model={} kbId={} temperature={} question='{}'",
                resolved.provider(), resolved.model(), req.getKbId(), temperature, LogSupport.abbr(question));

        // ── 2. 本次请求生效中的采样参数 ──
        //    ⚠️ 必须从模型默认选项 mutate 一份再改
        //    (new 一个空 ChatOptions 会把 model / api_key / max_tokens 全丢掉,见 PromptOptionsSupport)。
        ChatOptions options = PromptOptionsSupport.merge(chatModel,
                router.thinkingBudgetOf(resolved.provider()), temperature, null);

        // ── 3. 建 emitter ──
        //    ⚠️ **要早于 advisor 的组装**:advisor 要用它把「这次检索到了哪几条知识」
        //    推给前端(event: knowledge),拿不到 emitter 就推不了。
        SseEmitter emitter = new SseEmitter(sseProps.getTimeoutMs());

        // ── 4. 组装请求:系统提示词(客服身份)+ 本轮提问 ──
        //    委托给 ChatPromptFactory:「请求长什么样」只有它说了算,
        //    这样客服问答和 /v2/ai/**、/chat/completion 发给模型的请求是同一套。
        ChatClient.ChatClientRequestSpec spec = promptFactory.build(
                clientOf(resolved, chatModel), options, List.of(), CUSTOMER_ROLE, question, List.of());

        // ── 5. 挂上 RAG advisor:调模型之前去知识库检索,把命中内容拼进本轮提问 ──
        //    ⚠️ advisor 是「每请求一个」的:知识库 ID、检索条数都是这次请求自己的参数。
        spec.advisors(new CustomerServiceAdvisor(ragService, req.getKbId(), req.getTopK(),
                hits -> sendKnowledge(emitter, hits)));

        // ── 6. 流式输出 ──
        //    ⚠️ 每次调用都是一条全新的流:厂商把这一轮挂起时后端会自动重试
        //    (见 app.chat-retry.pause-turn-attempts)。
        SseChatSupport.pump(
                () -> spec.stream().chatResponse()
                        // ⚠️ 厂商的报错原文是一坨 JSON,前端读不懂 —— 就地翻译成一句能照着改的话
                        .onErrorMap(ex -> ModelErrorSupport.wrap(ex, router, resolved)),
                retryProps.getPauseTurnAttempts(),
                emitter,
                answer -> log.info("[customer-chat] 回答完成,{} 字", answer.length()),
                (reason, attempts) -> log.warn("[customer-chat] 没有正文输出,finishReason={} 试了 {} 次 → {}",
                        reason, attempts, ChatContentSupport.emptyAnswerTip(reason, attempts)));
        return emitter;
    }

    /**
     * 把「这次检索到了哪几条知识」推给前端 —— {@code event: knowledge}。
     *
     * <p>⚠️ <b>为什么要给前端</b>:客服的回答是「照着知识库说的」,
     * 用户凭什么信?把来源摆出来(哪个文件、哪一节、多近),
     * 用户自己能判断「这条答案是不是从知识库里来的」——
     * 顺带也让「检索到了但没答好」这类问题能被发现。
     *
     * @param emitter SSE 连接
     * @param hits   命中的知识块
     */
    private void sendKnowledge(SseEmitter emitter, List<RagHitVO> hits) {
        if (hits == null || hits.isEmpty()) {
            return;
        }
        try {
            emitter.send(SseEmitter.event().name("knowledge")
                    .data(StreamPayload.knowledge(hits)));
            log.info("[customer-chat] 推送知识来源 {} 条", hits.size());
        } catch (IOException | IllegalStateException e) {
            // ⚠️ 客户端已经断开 —— 忽略(来源只是补充信息,不影响正文)
            log.debug("[customer-chat] 知识来源推送失败(客户端可能已断开): {}", e.getMessage());
        }
    }

    /**
     * 取(并缓存)这个模型对应的 ChatClient。
     *
     * <p>advisor 链跟默认那个 ChatClient 一致(共用 {@code ChatClientConfig#defaultAdvisors}),
     * 但<b>系统提示词不一样</b>:用 {@code composeSystem(CUSTOMER_ROLE)} 把身份换成客服角色、只保留共用的格式规则,
     * 免得「同一个问题,走这个接口和走 /v2/ai 的输出格式不一样」。
     */
    private ChatClient clientOf(Resolved resolved, ChatModel chatModel) {
        return clients.computeIfAbsent(resolved.provider() + ":" + resolved.model(),
                key -> ChatClient.builder(chatModel)
                        .defaultSystem(ChatClientConfig.composeSystem(CUSTOMER_ROLE))
                        .defaultAdvisors(ChatClientConfig.defaultAdvisors())
                        .build());
    }
}
