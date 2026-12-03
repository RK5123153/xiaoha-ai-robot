package com.quanxiaoha.xiaohaairobot.support;

import com.quanxiaoha.xiaohaairobot.service.RerankService;
import org.springframework.ai.document.Document;

import java.util.ArrayList;
import java.util.List;

/**
 * 桩 Rerank 服务 —— 测试用,不调厂商接口(那是<b>按 token 计费</b>的)。
 *
 * <p>它把「送进来几块」记下来,好断言「候选池多大」「送进重排的是哪几块」;
 * 返回什么由测试自己摆({@link #setResult}),想验「重排挂了」的降级
 * 就调 {@link #fail(boolean)}。
 */
public class StubRerankService implements RerankService {

    /** 每次送进来的候选 */
    private final List<List<Document>> calls = new ArrayList<>();

    /** 返回什么;null = 原样返回(和真的实现「关掉开关」时一样) */
    private List<Document> result;

    /** 把候选<b>倒过来</b>返回 —— 验「顺序真的按重排结果走」用 */
    private boolean reverse;

    /** 故意抛异常(验「重排炸了不能拖垮检索链路」) */
    private boolean fail;

    @Override
    public List<Document> rerank(String question, List<Document> candidates) {
        calls.add(List.copyOf(candidates));
        if (fail) {
            throw new IllegalStateException("桩:故意失败");
        }
        if (reverse) {
            List<Document> reversed = new ArrayList<>(candidates);
            java.util.Collections.reverse(reversed);
            return reversed;
        }
        return (result == null) ? candidates : result;
    }

    /** 摆好重排后该返回什么(null = 原样返回) */
    public void setResult(List<Document> documents) {
        this.result = documents;
    }

    /** 把候选倒过来返回(验顺序真的跟着重排走) */
    public void reverseOrder(boolean reverse) {
        this.reverse = reverse;
    }

    /** 让重排抛异常 */
    public void fail(boolean fail) {
        this.fail = fail;
    }

    /** 被调了几次 */
    public int callCount() {
        return calls.size();
    }

    /** 最近一次送进来的候选 */
    public List<Document> lastCandidates() {
        return calls.isEmpty() ? List.of() : calls.get(calls.size() - 1);
    }
}
