package com.quanxiaoha.xiaohaairobot.controller;

import com.quanxiaoha.xiaohaairobot.exception.BizException;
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
 * 全局异常处理 —— 统一错误出口,响应体保持 Spring 默认形状(timestamp/status/error/message/path)。
 *
 * <p>⚠️ 生产环境 {@code spring.web.error.include-message=never} 会丢掉 {@code ResponseStatusException} 的中文原因,这里接管后不受影响;未预期的异常只给一句笼统说明,堆栈只进日志。
 */
@RestControllerAdvice
public class ApiExceptionHandler {

    private static final Logger log = LoggerFactory.getLogger(ApiExceptionHandler.class);

    /**
     * 业务异常 —— 各控制器主动抛的那些;message 是我们自己写的中文说明,直接透传给客户端。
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
     * 业务异常 —— 各处主动抛的 {@link BizException}(带业务异常码)。
     *
     * <p>⚠️ 响应体<b>沿用</b> Spring 默认形状(timestamp/status/error/message/path),只是多带一个
     * {@code errorCode} —— 前端现有的错误处理读的是 {@code message},不能因为加了个业务码就换形状。
     */
    @ExceptionHandler(BizException.class)
    public ResponseEntity<Map<String, Object>> handleBizException(BizException ex,
                                                                   HttpServletRequest request) {
        HttpStatus status = (ex.getHttpStatus() != null) ? ex.getHttpStatus() : HttpStatus.BAD_REQUEST;
        log.warn("[api] {} {} -> {} ({}): {}", request.getMethod(), request.getRequestURI(),
                status.value(), ex.getErrorCode(), ex.getErrorMessage());
        Map<String, Object> body = body(status, ex.getErrorMessage(), request);
        body.put("errorCode", ex.getErrorCode());
        return ResponseEntity.status(status).body(body);
    }

    /**
     * 请求体不是合法 JSON —— 比如前端少个逗号。
     *
     * <p>⚠️ 它没有实现 {@link ErrorResponse},兜底 handler 会变成 500,但「JSON 写错了」当然是客户端的错,应该是 400。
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
     * <p>这里兜住漏网的 {@code IllegalArgumentException}(控制器自己 catch 后抛的那种走上一条)。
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
     * <p>⚠️ Spring 自己的异常要保留原状态码(缺参数 400、路径不存在 404……),全变成 500 会让前端分不清是参数错还是服务端坏;其余异常响应里不给异常信息(可能是类名、路径、SQL),只给一句笼统说明,完整堆栈进日志。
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
