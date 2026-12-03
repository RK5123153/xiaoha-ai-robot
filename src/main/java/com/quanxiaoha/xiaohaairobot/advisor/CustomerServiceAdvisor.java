package com.quanxiaoha.xiaohaairobot.advisor;

import com.quanxiaoha.xiaohaairobot.model.vo.customer.RagHitVO;
import com.quanxiaoha.xiaohaairobot.service.RagService;
import com.quanxiaoha.xiaohaairobot.support.LogSupport;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.ai.chat.client.ChatClientRequest;
import org.springframework.ai.chat.client.ChatClientResponse;
import org.springframework.ai.chat.client.advisor.api.CallAdvisor;
import org.springframework.ai.chat.client.advisor.api.CallAdvisorChain;
import org.springframework.ai.chat.client.advisor.api.StreamAdvisor;
import org.springframework.ai.chat.client.advisor.api.StreamAdvisorChain;
import org.springframework.ai.chat.messages.Message;
import org.springframework.ai.chat.messages.UserMessage;
import org.springframework.ai.chat.prompt.Prompt;
import org.springframework.ai.chat.prompt.PromptTemplate;
import org.springframework.core.Ordered;
import reactor.core.publisher.Flux;
import reactor.core.scheduler.Schedulers;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.function.Consumer;

/**
 * 智能客服 Advisor —— <b>调模型之前先去知识库检索,把命中内容拼进本轮提问</b>(教程里的
 * {@code CustomerServiceAdvisor})。
 *
 * <p>它是「RAG」这件事在本项目里的落点:用户问一句 → 向量库捞出最像的几块 →
 * 把这几块和问题拼成一条更长的用户消息 → 交给模型作答。
 *
 * <p><b>和教程版本的三个差别</b>(都是本项目实际需要的):
 * <ol>
 *   <li><b>检索走 {@link RagService} 而不是裸的 {@code VectorStore}</b> —— 裸检索是「永远返回
 *       top-k」,哪怕一条都不相关(问「北京今天天气怎么样」在只有 4 条知识的库里也会返回 4 条);
 *       {@code RagService} 多了两道闸门:余弦距离阈值(不相关的直接丢掉)和
 *       「文件还在不在」的校验(文件被删了,它的向量也该作废)。</li>
 *   <li><b>系统提示词原样保留</b> —— 教程里那种「用模板重新造一条 Prompt」的写法会把
 *       system 消息一起丢掉(客服的身份、作答规则全没了)。这里只换掉<b>用户消息</b>那一段,
 *       system 和采样参数(model / temperature)都留着。</li>
 *   <li><b>请求上下文用 {@code mutate()} 搬过去</b> —— 教程里的
 *       {@code ChatClientRequest.builder().prompt(newPrompt).build()} 会把请求上下文
 *       (advisor 参数、工具上下文)全丢掉;{@code mutate()} 是「在原请求上改提示词」,
 *       上下文原样带过去。</li>
 * </ol>
 *
 * <p><b>一条都没检索到时,上下文那一段写「没查到」</b>(而不是什么都不拼)——
 * 模型只有看得见这一段,才知道该走系统提示词里的兜底话术,而不是拿自己的知识编一个答案。
 * 详见 {@link #NO_HIT_CONTEXT}。
 *
 * <p><b>order 的意义</b>:Spring AI 的 advisor 链按 order 升序排,order 小的在<b>外层</b>
 * (先执行、最后收到响应)。这里取 {@link Ordered#HIGHEST_PRECEDENCE} + 100 ——
 * 比工具 advisor(HIGHEST_PRECEDENCE + 300)更靠外,意思是<b>检索一次就够</b>,
 * 不用模型每调一次工具就重新检索一次;也意味着日志类 advisor 看到的是<b>增强后</b>的提示词。
 */
public class CustomerServiceAdvisor implements CallAdvisor, StreamAdvisor {

    private static final Logger log = LoggerFactory.getLogger(CustomerServiceAdvisor.class);

    /** 命中内容 + 用户问题的拼装模板 */
    private static final PromptTemplate CONTEXT_TEMPLATE = new PromptTemplate("""
            {context}

            ## 用户问题
            {question}
            """);

    /**
     * 一条都没检索到时,上下文那一段写什么。
     *
     * <p>⚠️ <b>不能什么都不拼</b>:用户消息里没有「上下文」这一段时,模型看到的就是一条
     * 光秃秃的问题 —— 它分不清「这个问题知识库里没有」和「你压根没给我知识」,
     * 于是就拿自己的知识编一个答案(实测:问「用 java 写个冒泡排序」,模型照样把代码写了出来,
     * 而不是回「这个我暂时没查到」)。
     * 把「没查到」明明白白写出来,系统提示词里的兜底规则才落得了地。
     */
    private static final String NO_HIT_CONTEXT = "(本次没有检索到与该问题相关的知识库内容)";

    /** 知识库检索 */
    private final RagService ragService;

    /**
 * 知识库 ID —— <b>检索只在这个知识库里进行</b>(多知识库业务隔离)。
 *
 * <p>⚠️ <b>null = 查全部知识库</b>:不按库过滤时,所有库的内容都会进上下文。
 * 正常的前端流程一定会带上知识库 ID(下拉框选的)。
 */
    private final Long kbId;

    /** 检索取几条;<=0 = 用配置里的默认值 */
    private final int topK;

    /**
     * 「这次检索到了什么」的回调 —— 用来把命中内容通知给外面(比如推给前端)。
     *
     * <p>⚠️ <b>可以没有</b>(null):不关心来源的话,传 null 就行。
     * 回调抛异常也不该影响这一轮问答 —— 它只是「顺带告诉用户依据了哪几条」。
     */
    private final Consumer<List<RagHitVO>> hitListener;

    /**
     * @param ragService 知识库检索
     * @param kbId       知识库 ID(null = 全部)
     * @param topK       检索条数(null / <=0 = 用默认值)
     */
    public CustomerServiceAdvisor(RagService ragService, Long kbId, Integer topK) {
        this(ragService, kbId, topK, null);
    }

    /**
     * @param ragService  知识库检索
     * @param kbId        知识库 ID(null = 全部)
     * @param topK        检索条数(null / <=0 = 用默认值)
     * @param hitListener 「检索到了什么」的回调(null = 不通知)
     */
    public CustomerServiceAdvisor(RagService ragService, Long kbId, Integer topK,
                                  Consumer<List<RagHitVO>> hitListener) {
        this.ragService = ragService;
        this.kbId = kbId;
        this.topK = (topK == null || topK <= 0) ? 0 : topK;
        this.hitListener = hitListener;
    }

    /**
     * 同步调用 —— 检索 + 增强,然后照常往下走。
     */
    @Override
    public ChatClientResponse adviseCall(ChatClientRequest request, CallAdvisorChain chain) {
        return chain.nextCall(augment(request));
    }

    /**
     * 流式调用 —— 检索 + 增强,然后照常往下走。
     *
     * <p>⚠️ <b>检索是阻塞的</b>(要问向量库,可能还要调 embedding 接口,几百毫秒到几秒都有) ——
     * 而 advisor 链是在<b>订阅之前</b>就组装的(不是等到订阅时才跑),
     * 直接写 `chain.nextStream(augment(request))` 就等于让 servlet 线程站着等检索返回。
     * 这里用 {@code defer + subscribeOn} 把整段挪到 boundedElastic 上:
     * servlet 线程立刻返回,前端能先收到 SSE 响应头。
     */
    @Override
    public Flux<ChatClientResponse> adviseStream(ChatClientRequest request, StreamAdvisorChain chain) {
        return Flux.defer(() -> chain.nextStream(augment(request)))
                .subscribeOn(Schedulers.boundedElastic());
    }

    @Override
    public int getOrder() {
        // 比工具 advisor 更靠外 → 检索一次就够,不用每调一次工具就重查一遍
        return Ordered.HIGHEST_PRECEDENCE + 100;
    }

    @Override
    public String getName() {
        return this.getClass().getSimpleName();
    }

    /**
     * 把「检索到了什么」告诉外面 —— 出问题也不该影响这一轮问答。
     *
     * @param hits 命中的知识块
     */
    private void notifyHits(List<RagHitVO> hits) {
        if (hitListener == null || hits == null || hits.isEmpty()) {
            return;
        }
        try {
            hitListener.accept(hits);
        } catch (RuntimeException e) {
            // ⚠️ 通知失败只是「前端少显示一份来源」,不该让整个问答失败
            log.warn("[customer-advisor] 推送检索命中失败: {}", e.getMessage());
        }
    }

    /**
     * 检索知识库,把命中内容拼进本轮提问。
     *
     * @param request 原始请求
     * @return 提示词增强过的请求
     */
    private ChatClientRequest augment(ChatClientRequest request) {
        Prompt prompt = request.prompt();
        String question = prompt.getUserMessage().getText();

        List<RagHitVO> hits = ragService.search(question, kbId, topK);
        // ⚠️ 通知外面「这次检索到了什么」(前端要展示「依据哪几条知识」)
        //    —— 放在检索之后、拼提示词之前:失败也不该影响这一轮问答
        notifyHits(hits);
        // ⚠️ 没命中也要把「上下文」这一段拼进去(见 NO_HIT_CONTEXT 的说明):
        //    模型得看得见「这次没查到」,才会走系统提示词里的兜底话术,
        //    而不是拿自己的知识编一个答案出来。
        String context;
        if (hits.isEmpty()) {
            log.info("[customer-advisor] 没检索到知识,按「没查到」处理:'{}'", LogSupport.abbr(question));
            context = NO_HIT_CONTEXT;
        } else {
            // RagService#buildContext 已经把每块知识的出处(文件名)标好了 ——
            // 模型照着知识回答时,前端要能告诉用户「这句是知识库里哪一条说的」
            context = ragService.buildContext(hits);
            log.info("[customer-advisor] 命中 {} 条知识,已拼进本轮提问", hits.size());
        }
        String augmented = CONTEXT_TEMPLATE.render(Map.of("context", context, "question", question));

        // ⚠️ 只换掉最后那条用户消息:system 消息(客服身份 + 作答规则)和采样参数都原样留着
        List<Message> messages = new ArrayList<>(prompt.getInstructions());
        for (int i = messages.size() - 1; i >= 0; i--) {
            if (messages.get(i) instanceof UserMessage) {
                messages.set(i, new UserMessage(augmented));
                break;
            }
        }
        Prompt newPrompt = new Prompt(messages, prompt.getOptions());

        // ⚠️ 用 mutate():它是「在原请求上换个提示词」,请求上下文(advisor 参数 / 工具上下文)原样带过去;
        //    教程里那种 ChatClientRequest.builder().prompt(newPrompt).build() 会把上下文全丢掉。
        return request.mutate().prompt(newPrompt).build();
    }
}
