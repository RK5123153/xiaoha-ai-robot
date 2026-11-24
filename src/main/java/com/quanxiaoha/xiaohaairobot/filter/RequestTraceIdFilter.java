package com.quanxiaoha.xiaohaairobot.filter;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.slf4j.MDC;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;

import java.io.IOException;
import java.util.UUID;

/**
 * 请求追踪 ID 过滤器 —— 给每个请求发一个 ID,塞进 MDC,日志里就能靠它把「同一个请求」的日志串起来。
 *
 * <p>为什么需要:本项目是个聊天后端,同一个时刻可能有几十个 SSE 请求在跑,它们的日志会交错着刷屏。
 * 光看「哪个线程打的」根本分不出是哪个请求;有了 traceId,一行 {@code grep 3f2a91c4} 就能把
 * 一次请求的「切面入参 → 模型调用 → 工具调用 → 切面出参」全捞出来。
 *
 * <p>ID 的来源:优先用请求头 {@code X-Request-Id}(前端或网关传了就沿用,方便和链路追踪系统对齐),
 * 没有就自己生成一个 12 位随机串。
 *
 * <p>⚠️ 两个坑:
 * <ol>
 *   <li><b>必须用完就清 MDC</b>:Tomcat 的工作线程是复用的,MDC 不清的话,下一个请求会带着上一个请求的
 *       traceId 打日志 —— 串起来的是「不相干的两个请求」,比没有 traceId 更误导人。</li>
 *   <li><b>不能直接信请求头</b>:客户端可以传任意内容(超长、含换行),照抄进日志就成了「日志注入」。
 *       所以只认 {@code [A-Za-z0-9_-]} 且限长,不合规就自己生成一个。</li>
 * </ol>
 *
 * <p>⚠️ <b>SSE 流式响应的局限</b>:SSE 的内容是容器在<b>另一个线程</b>上异步写出去的,MDC 不会自动跟过去,
 * 所以「流式输出中」的那些日志没有 traceId(日志里那一段是空的)。请求开始/结束那两条(切面打的)有。
 * 要给流式也带上,得在派发线程里手动把 MDC 复制过去。
 */
@Component
@Order(Ordered.HIGHEST_PRECEDENCE)
public class RequestTraceIdFilter extends OncePerRequestFilter {

    /** 请求头名:前端/网关可以自己传,传了就沿用 */
    public static final String TRACE_ID_HEADER = "X-Request-Id";

    /** MDC 里的 key —— 和 log4j2.xml 的 %X{traceId} 对应,改名字记得两边一起改 */
    public static final String MDC_KEY = "traceId";

    /** 客户端传来的 ID 最长接受多少字符(超了就算非法) */
    private static final int MAX_INCOMING_LENGTH = 64;

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response,
                                    FilterChain filterChain) throws ServletException, IOException {
        String traceId = resolveTraceId(request.getHeader(TRACE_ID_HEADER));
        MDC.put(MDC_KEY, traceId);
        // 回写到响应头:前端报错时把这个 ID 报过来,后端一 grep 就定位到了
        response.setHeader(TRACE_ID_HEADER, traceId);
        try {
            filterChain.doFilter(request, response);
        } finally {
            // 工作线程会被复用,必须清 —— 见类注释里的第一个坑
            MDC.remove(MDC_KEY);
        }
    }

    /**
     * 定 traceId:请求头合法就用它,否则自己生成。
     *
     * @param incoming 请求头里带的原始值(可能为 null)
     * @return 一个只含字母数字和下划线横杠、长度可控的 ID
     */
    private String resolveTraceId(String incoming) {
        if (incoming != null && isAcceptable(incoming)) {
            return incoming;
        }
        // 12 位随机十六进制:够区分并发请求,又不至于把日志撑得难看
        return UUID.randomUUID().toString().replace("-", "").substring(0, 12);
    }

    /**
     * 判断客户端传来的 ID 能不能用 —— 只认字母、数字、下划线、横杠,且限长。
     *
     * <p>挡掉的是「日志注入」:内容带换行/控制字符的话,拼进日志行就能伪造出另一行日志。
     */
    private boolean isAcceptable(String value) {
        if (value.isEmpty() || value.length() > MAX_INCOMING_LENGTH) {
            return false;
        }
        for (int i = 0; i < value.length(); i++) {
            char c = value.charAt(i);
            boolean ok = (c >= 'a' && c <= 'z') || (c >= 'A' && c <= 'Z')
                    || (c >= '0' && c <= '9') || c == '_' || c == '-';
            if (!ok) {
                return false;
            }
        }
        return true;
    }
}
