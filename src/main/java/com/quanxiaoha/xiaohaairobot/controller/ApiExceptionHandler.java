package com.quanxiaoha.xiaohaairobot.controller;

import jakarta.servlet.http.HttpServletRequest;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;
import org.springframework.http.converter.HttpMessageNotReadableException;
import org.springframework.web.ErrorResponse;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;
import org.springframework.web.server.ResponseStatusException;

import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * 全局异常处理 —— 把所有错误出口统一成一种形状。
 *
 * <p><b>为什么必须有它</b>:项目里 12 个控制器都精心写了中文错误原因
 * ("maxTokens=2048 太小了…"、"provider 'bailian' 没有配置 API key…"),
 * 但这些原因是通过 {@code ResponseStatusException} 的 message 带出去的,
 * 而 Spring 默认的 {@code BasicErrorController} 要靠
 * {@code spring.web.error.include-message} 才会把它放进响应体 ——
 * <b>而生产环境把它设成了 {@code never}</b>(怕泄露内部信息)。
 * 结果就是:开发时前端看到「图片太大,上限 10 MB」,生产里只看到一句
 * 「Internal Server Error」,排查时两边对不上。
 *
 * <p>这里接管之后,错误体由我们自己生成,<b>不受 include-message 配置影响</b>。
 *
 * <p><b>响应体形状与 Spring 默认保持一致</b>({@code timestamp/status/error/message/path}),
 * 这样前端现有的错误解析逻辑不用改 —— 这是「不改 HTTP 契约」的要求。
 *
 * <p><b>安全边界</b>:
 * <ul>
 *   <li>{@link ResponseStatusException} 的 message 是<b>我们自己写的</b>中文说明,
 *       可以放心给客户端</li>
 *   <li>其它未预期的异常 → 响应里只给一句笼统说明,<b>堆栈只进日志</b>,
 *       绝不能把内部异常信息(类名、路径、SQL)漏给客户端</li>
 * </ul>
 */
@RestControllerAdvice
public class ApiExceptionHandler {

    private static final Logger log = LoggerFactory.getLogger(ApiExceptionHandler.class);

    /**
     * 业务异常 —— 各控制器主动抛的那些(参数不对、没配 key、上游报错……)。
     *
     * <p>message 是我们自己写的中文说明,直接透传给客户端。
     */
    @ExceptionHandler(ResponseStatusException.class)
    public ResponseEntity<Map<String, Object>> handleResponseStatus(ResponseStatusException ex,
                                                                    HttpServletRequest request) {
        HttpStatus status = HttpStatus.resolve(ex.getStatusCode().value());
        status = (status != null) ? status : HttpStatus.INTERNAL_SERVER_ERROR;
        String reason = ex.getReason();
        if (status.is5xxServerError()) {
            // 5xx 也要记日志:错误原因虽然给了前端,但服务端得留痕
            log.warn("[api] {} {} -> {}: {}", request.getMethod(), request.getRequestURI(),
                    status.value(), reason, ex);
        }
        return ResponseEntity.status(status).body(body(status, reason, request));
    }

    /**
     * 请求体不是合法 JSON —— 比如前端少个逗号。
     *
     * <p>⚠️ 这个异常<b>没有</b>实现 {@link ErrorResponse},所以兜底 handler 会把它变成 500 ——
     * 但「JSON 写错了」当然是客户端的错,应该是 400。
     */
    @ExceptionHandler(HttpMessageNotReadableException.class)
    public ResponseEntity<Map<String, Object>> handleUnreadableBody(HttpMessageNotReadableException ex,
                                                                     HttpServletRequest request) {
        log.warn("[api] {} {} -> 400(请求体解析失败): {}", request.getMethod(), request.getRequestURI(),
                ex.getMessage());
        return ResponseEntity.badRequest()
                .body(body(HttpStatus.BAD_REQUEST, "请求体不是合法的 JSON", request));
    }

    /**
     * 参数不合法 —— 比如图片解析失败、提示词为空。
     *
     * <p>这些以前是各控制器自己 catch 后抛 {@code ResponseStatusException},
     * 这里兜住漏网的(比如某个工具方法直接抛了 {@code IllegalArgumentException})。
     */
    @ExceptionHandler(IllegalArgumentException.class)
    public ResponseEntity<Map<String, Object>> handleIllegalArgument(IllegalArgumentException ex,
                                                                       HttpServletRequest request) {
        log.warn("[api] {} {} -> 400: {}", request.getMethod(), request.getRequestURI(), ex.getMessage());
        return ResponseEntity.badRequest().body(body(HttpStatus.BAD_REQUEST, ex.getMessage(), request));
    }

    /**
     * 兜底:没被上面两类接住的异常。
     *
     * <p><b>但 Spring 自己的那类异常要保留原状态码</b>:缺必填参数(400)、
     * 请求体不是合法 JSON(400)、路径不存在(404)…… 这些在 Spring 6+ 里都实现了
     * {@link ErrorResponse},状态码就在它身上。全变成 500 是错的
     * (「少传一个参数」报 500,前端没法区分是自己参数写错还是服务端坏了)。
     *
     * <p>其余异常响应里<b>不给</b>异常信息(可能是内部类名、路径、SQL),
     * 只给一句笼统说明;完整堆栈进日志。
     */
    @ExceptionHandler(Exception.class)
    public ResponseEntity<Map<String, Object>> handleUnexpected(Exception ex, HttpServletRequest request) {
        // Spring 自己的异常:保留它带的状态码和说明
        if (ex instanceof ErrorResponse errorResponse) {
            HttpStatus status = HttpStatus.resolve(errorResponse.getStatusCode().value());
            status = (status != null) ? status : HttpStatus.INTERNAL_SERVER_ERROR;
            if (status.is5xxServerError()) {
                log.warn("[api] {} {} -> {}: {}", request.getMethod(), request.getRequestURI(),
                        status.value(), errorResponse.getBody().getDetail(), ex);
            }
            return ResponseEntity.status(status)
                    .body(body(status, errorResponse.getBody().getDetail(), request));
        }

        log.error("[api] {} {} -> 500: {}", request.getMethod(), request.getRequestURI(),
                ex.getMessage(), ex);
        return ResponseEntity.status(HttpStatus.INTERNAL_SERVER_ERROR)
                .body(body(HttpStatus.INTERNAL_SERVER_ERROR, "服务器内部错误,请稍后再试", request));
    }

    /** 组装错误体 —— 字段与 Spring 默认的错误体一致 */
    private static Map<String, Object> body(HttpStatus status, String message, HttpServletRequest request) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("timestamp", Instant.now().toString());
        body.put("status", status.value());
        body.put("error", status.getReasonPhrase());
        body.put("message", (message == null || message.isBlank()) ? status.getReasonPhrase() : message);
        body.put("path", request.getRequestURI());
        return body;
    }
}
