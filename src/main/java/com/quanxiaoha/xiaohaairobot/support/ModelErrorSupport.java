package com.quanxiaoha.xiaohaairobot.support;

import com.quanxiaoha.xiaohaairobot.config.ChatModelRouter;
import com.quanxiaoha.xiaohaairobot.config.ChatModelRouter.Resolved;
import com.quanxiaoha.xiaohaairobot.exception.ModelCallException;

import java.util.List;

/**
 * 厂商报错 → 一句能照着改的话。
 *
 * <p>两条「能按请求换模型」的对话路径({@code /chat/completion} 和 {@code /customer-service/chat})共用这一层翻译:
 * 写两遍的话,改一处忘了另一处,用户就会在某个接口上看到「unknown model 'xxx'」这种没法处理的原文。
 */
public final class ModelErrorSupport {

    private ModelErrorSupport() {
    }

    /**
     * 把厂商的原始报错整理成一句中文,并附上「这个 provider 下还有哪些模型能用」。
     *
     * <p>⚠️ <b>但内容安全拦截不能附</b>:那类错误跟选哪个模型没关系,同一个 provider 下的模型
     * 全都会被拦。附上去只会让用户以为「换个模型就能答出来」,于是连着换好几次、次次都失败。
     *
     * @param ex       厂商抛回来的原始异常(从里面扒出厂商的 message)
     * @param router   模型路由(用来列可用模型)
     * @param resolved 本次路由到的 (provider, 模型 ID)
     * @return 能直接端给用户看的一句话
     */
    public static String tip(Throwable ex, ChatModelRouter router, Resolved resolved) {
        String tip = ChatContentSupport.errorTip(ex);
        if (ChatContentSupport.isContentBlocked(ex)) {
            return tip;
        }
        List<String> available = router.availableModels(resolved.provider());
        if (!available.isEmpty()) {
            tip = tip + "。可用模型:" + String.join("、", available);
        }
        return tip;
    }

    /**
     * 整理好的报错 → 包成 {@link ModelCallException}(SSE 的 error 事件里直接把它的消息端出去)。
     *
     * @param ex        厂商抛回来的原始异常
     * @param router    模型路由(用来列可用模型)
     * @param resolved  本次路由到的 (provider, 模型 ID)
     */
    public static ModelCallException wrap(Throwable ex, ChatModelRouter router, Resolved resolved) {
        return new ModelCallException(tip(ex, router, resolved), ex);
    }
}
