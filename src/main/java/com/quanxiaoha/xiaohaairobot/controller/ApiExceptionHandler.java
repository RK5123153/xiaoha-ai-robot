package com.quanxiaoha.xiaohaairobot.controller;

import com.quanxiaoha.xiaohaairobot.enums.ResponseCodeEnum;
import com.quanxiaoha.xiaohaairobot.exception.BizException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.beans.TypeMismatchException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.converter.HttpMessageNotReadableException;
import org.springframework.web.ErrorResponse;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.MethodArgumentNotValidException;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;
import org.springframework.web.method.annotation.HandlerMethodValidationException;
import org.springframework.web.multipart.MaxUploadSizeExceededException;
import org.springframework.web.server.ResponseStatusException;

import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.stream.Collectors;

/**
 * 全局异常处理 —— 统一错误出口,响应体保持 Spring 默认形状(timestamp/status/error/message/path)。
 *
 * <p>⚠️ 生产环境 {@code spring.web.error.include-message=never} 会丢掉 {@code ResponseStatusException} 的中文原因,这里接管后不受影响;未预期的异常只给一句笼统说明,堆栈只进日志。
 *
 * <p>⚠️ <b>整个项目只保留这一个 {@code @RestControllerAdvice}</b>:再写一个同样处理
 * {@code Exception.class} 的全局异常捕获器,两个 advice 谁先谁后取决于 bean 顺序 ——
 * 同一个异常有时返回这一种形状、有时返回那一种,前端会懵。错误响应体的形状也就这一种。
 *
 * <p>⚠️ 成功响应另有 {@code Response} 信封(新接口用),但<b>错误</b>响应体保持 Spring 的形状 ——
 * 前端现有的错误处理读的是 {@code message} 字段,不能为了统一而改形状。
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
        return json(status, body(status, reason, request));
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
        return json(status, withErrorCode(body(status, ex.getErrorMessage(), request), ex.getErrorCode()));
    }

    /**
     * 参数校验失败({@code @Valid @RequestBody})—— 把每个不通过的字段拼成一句话给前端。
     *
     * <p>例:{@code email 邮箱格式不正确, 当前值: '123124qq.com'; }
     */
    @ExceptionHandler(MethodArgumentNotValidException.class)
    public ResponseEntity<Map<String, Object>> handleMethodArgumentNotValid(MethodArgumentNotValidException ex,
                                                                           HttpServletRequest request) {
        StringBuilder sb = new StringBuilder();
        ex.getBindingResult().getFieldErrors().forEach(error ->
                sb.append(error.getField())
                        .append(" ")
                        .append(error.getDefaultMessage())
                        .append(", 当前值: '")
                        .append(error.getRejectedValue())
                        .append("'; "));
        String message = sb.toString();
        log.warn("[api] {} {} -> 400 ({}): {}", request.getMethod(), request.getRequestURI(),
                ResponseCodeEnum.PARAM_NOT_VALID.getErrorCode(), message);
        return json(HttpStatus.BAD_REQUEST,
                withErrorCode(body(HttpStatus.BAD_REQUEST, message, request),
                        ResponseCodeEnum.PARAM_NOT_VALID.getErrorCode()));
    }

    /**
     * 方法参数校验失败(Spring 6.1+ 内置的方法校验:把 {@code @Min/@Max} 标在 {@code @RequestParam} 上)。
     *
     * <p>⚠️ 它继承自 {@link ResponseStatusException},所以上一条兜底本来就能接住它;
     * 这里单独处理是为了多带一个业务异常码(前端好区分「参数错」还是「其它错」)。
     */
    @ExceptionHandler(HandlerMethodValidationException.class)
    public ResponseEntity<Map<String, Object>> handleHandlerMethodValidation(HandlerMethodValidationException ex,
                                                                               HttpServletRequest request) {
        String message = ex.getAllErrors().stream()
                .map(error -> (error.getDefaultMessage() == null) ? error.toString() : error.getDefaultMessage())
                .collect(Collectors.joining("; "));
        log.warn("[api] {} {} -> 400 ({}): {}", request.getMethod(), request.getRequestURI(),
                ResponseCodeEnum.PARAM_NOT_VALID.getErrorCode(), message);
        return json(HttpStatus.BAD_REQUEST,
                withErrorCode(body(HttpStatus.BAD_REQUEST, message, request),
                        ResponseCodeEnum.PARAM_NOT_VALID.getErrorCode()));
    }

    /**
     * 参数类型对不上 —— 比如 {@code chunkNumber=abc}(本该是数字)。
     *
     * <p>⚠️ <b>得单独接住它</b>:Spring 自己的 {@code DefaultHandlerExceptionResolver}
     * 会把它转成 400,但项目里有兜底的 {@code @ExceptionHandler(Exception.class)},
     * 那个 advice 先跑 —— 结果一个「参数写错了」变成了 500「服务器内部错误」,
     * 前端完全看不出是自己传错了参数。
     */
    @ExceptionHandler(TypeMismatchException.class)
    public ResponseEntity<Map<String, Object>> handleTypeMismatch(TypeMismatchException ex,
                                                                    HttpServletRequest request) {
        String message = "参数格式不对:" + ex.getPropertyName();
        log.warn("[api] {} {} -> 400(参数类型不匹配): {}", request.getMethod(), request.getRequestURI(),
                ex.getMessage());
        return json(HttpStatus.BAD_REQUEST,
                withErrorCode(body(HttpStatus.BAD_REQUEST, message, request),
                        ResponseCodeEnum.PARAM_NOT_VALID.getErrorCode()));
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
        return json(HttpStatus.BAD_REQUEST, body(HttpStatus.BAD_REQUEST, "请求体不是合法的 JSON", request));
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
        return json(HttpStatus.BAD_REQUEST, body(HttpStatus.BAD_REQUEST, ex.getMessage(), request));
    }

    /**
     * 上传文件超过容器的大小上限 —— {@code spring.servlet.multipart.max-file-size}。
     *
     * <p>⚠️ <b>单独接住它</b>:它实现了 {@code ErrorResponse}(兜底 handler 会按 413 返回),
     * 但兜底给的是英文 detail、没有业务错误码 —— 这里换成 400 + 中文提示 + errorCode,
     * 前端才能照着改。
     *
     * <p>⚠️ 应用层还有一道更严的检查({@code app.customer-service.max-file-size}),
     * 容器这层的上限刻意留得更大,就是为了让用户看到「文件超过 10MB 上限」这种能照着改的提示,
     * 而不是笼统的「上传失败」。
     */
    @ExceptionHandler(MaxUploadSizeExceededException.class)
    public ResponseEntity<Map<String, Object>> handleMaxUploadSize(MaxUploadSizeExceededException ex,
                                                                   HttpServletRequest request) {
        log.warn("[api] {} {} -> 400(上传文件超过大小上限): {}", request.getMethod(), request.getRequestURI(),
                ex.getMessage());
        return json(HttpStatus.BAD_REQUEST,
                withErrorCode(body(HttpStatus.BAD_REQUEST, "上传文件超过大小上限", request),
                        ResponseCodeEnum.UPLOAD_FILE_TOO_LARGE.getErrorCode()));
    }

    /**
     * 兜底:没被上面两类接住的异常。
     *
     * <p>⚠️ Spring 自己的异常要保留原状态码(缺参数 400、路径不存在 404……),全变成 500 会让前端分不清是参数错还是服务端坏;其余异常响应里不给异常信息(可能是类名、路径、SQL),只给一句笼统说明,完整堆栈进日志。
     *
     * @param ex       异常
     * @param request  当前请求
     * @param response 当前响应(用来判断「是不是已经开始写过了」)
     */
    @ExceptionHandler(Exception.class)
    public ResponseEntity<Map<String, Object>> handleUnexpected(Exception ex,
                                                                   HttpServletRequest request,
                                                                   HttpServletResponse response) {
        // ⚠️ 流式响应(SSE)已经开始往客户端写数据了 —— 再写一份 JSON 错误体会失败:
        //    响应头里的 Content-Type 已经是 text/event-stream,没有能写 JSON 的转换器,
        //    抛出的 HttpMessageNotWritableException 还会把真正的原始异常盖掉。
        //    这种情况(客户端中途断开最常见)什么都不做就行:客户端已经走了,前端也收到了 error 事件。
        if (response != null && response.isCommitted()) {
            log.warn("[api] {} {} -> 响应已经开始写出,不再追加错误体: {}",
                    request.getMethod(), request.getRequestURI(), ex.getMessage());
            return null;
        }

        // Spring 自己的异常:保留它带的状态码和说明
        if (ex instanceof ErrorResponse errorResponse) {
            HttpStatus status = HttpStatus.resolve(errorResponse.getStatusCode().value());
            status = (status != null) ? status : HttpStatus.INTERNAL_SERVER_ERROR;
            if (status.is5xxServerError()) {
                log.warn("[api] {} {} -> {}: {}", request.getMethod(), request.getRequestURI(),
                        status.value(), errorResponse.getBody().getDetail(), ex);
            }
            return json(status, body(status, errorResponse.getBody().getDetail(), request));
        }

        log.error("[api] {} {} -> 500: {}", request.getMethod(), request.getRequestURI(),
                ex.getMessage(), ex);
        return json(HttpStatus.INTERNAL_SERVER_ERROR,
                body(HttpStatus.INTERNAL_SERVER_ERROR, "服务器内部错误,请稍后再试", request));
    }

    /**
     * 组装错误响应 —— <b>显式指定 {@code Content-Type: application/json}</b>。
     *
     * <p>⚠️ <b>必须显式指定</b>,不能靠 Spring 按请求的 {@code Accept} 头去挑转换器:
     * <ul>
     *   <li>SSE 接口({@code POST /chat/completion})的客户端会发
     *       {@code Accept: text/event-stream};</li>
     *   <li>不显式指定的话,Spring 会按这个 Accept 做内容协商 ——
     *       <b>没有能把 JSON 写进 text/event-stream 的转换器</b>,
     *       协商直接失败,抛 {@code HttpMediaTypeNotAcceptableException}:
     *       响应变成 <b>406 + 空 body</b>(原本想给的 503 也丢了)。</li>
     *   <li>前端于是只能显示「请求失败(HTTP 406)」这种没有原因的提示 ——
     *       而这个错误的原因(比如「provider 'deepseek' 没有配置 API key」)恰恰是最该给用户看的。</li>
     * </ul>
     * 显式指定 contentType 之后,响应类型就此固定,{@code Accept} 头不再参与协商 ——
     * Spring 的规则是「响应头里已经写死了 Content-Type 就不做协商」
     * ({@code AbstractMessageConverterMethodProcessor} 里的 {@code isContentTypePreset})。
     *
     * @param status 状态码
     * @param body   错误体
     * @return 装好状态码和响应类型的响应
     */
    private static ResponseEntity<Map<String, Object>> json(HttpStatus status, Map<String, Object> body) {
        return ResponseEntity.status(status)
                .contentType(MediaType.APPLICATION_JSON)
                .body(body);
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

    /** 给错误体补一个业务异常码 */
    private static Map<String, Object> withErrorCode(Map<String, Object> body, String errorCode) {
        body.put("errorCode", errorCode);
        return body;
    }
}
