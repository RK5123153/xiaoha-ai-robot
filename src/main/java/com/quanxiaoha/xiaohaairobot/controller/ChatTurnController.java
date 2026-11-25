package com.quanxiaoha.xiaohaairobot.controller;

import com.quanxiaoha.xiaohaairobot.aspect.ApiOperationLog;
import com.quanxiaoha.xiaohaairobot.model.vo.chat.RollbackTurnRspVO;
import com.quanxiaoha.xiaohaairobot.service.ChatService;
import com.quanxiaoha.xiaohaairobot.utils.Response;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.annotation.Resource;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * 回滚最后一轮 —— 前端「重新生成」按钮的前置动作。
 *
 * <p><b>为什么在 {@code /chat/**} 而不是老的 {@code /v2/ai/**}</b>:
 * 回滚要动两处存储 —— 记忆窗口(Cassandra)和归档(PostgreSQL)——
 * 而归档只有新栈才有。挂在老栈下面的话,接口的语义会「只回滚一半」,
 * 用的人根本看不出来。老栈那个只回滚记忆窗口的接口已经被这里取代了。
 *
 * <p>⚠️ 安全:裸接口 —— 拿到 uuid 就能回滚别人的会话,生产环境必须加鉴权。
 */
@RestController
@RequestMapping("/chat")
@Tag(name = "对话 · 回滚最后一轮", description = "/chat/** —— 回滚最后一轮(重新生成的前置动作)")
public class ChatTurnController {

    /** 对话业务 */
    @Resource
    private ChatService chatService;

    /**
     * 回滚最后一轮 —— 删掉最后一轮问答(记忆窗口 + 归档都删)。
     *
     * <p>前端拿到 2xx 之后才重发同一个提问:不回滚的话,模型会带着上一版答案重答
     * (变成「在旧答案上改写」,而不是「换一个答案」)。
     *
     * <p>⚠️ <b>两处存储不一定都退</b>:归档三种结局都收,记忆窗口只收成功的轮次 ——
     * 最后一轮失败时(超时 / 思考链吃光 max_tokens / 上游 500),归档里退掉这一轮,
     * 记忆窗口里压根没有它,一步都不动(动了就退错轮,模型会凭空丢掉上一轮上下文)。
     * 所以出参里两个数字可能不相等,{@code memoryMessages} 是 0 是对的。
     *
     * <p>出参:{@code {"data":{"uuid":"...","memoryMessages":2,"archivedMessages":2}, ...}}
     *
     * @param uuid 会话 UUID(= 前端传的 chatId)
     */
    @DeleteMapping("/{uuid}/last-turn")
    @ApiOperationLog(description = "回滚最后一轮")
    public Response<RollbackTurnRspVO> rollbackLastTurn(@PathVariable String uuid) {
        return Response.success(chatService.rollbackLastTurn(uuid));
    }
}
