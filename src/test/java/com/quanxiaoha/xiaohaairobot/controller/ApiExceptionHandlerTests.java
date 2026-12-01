package com.quanxiaoha.xiaohaairobot.controller;

import com.quanxiaoha.xiaohaairobot.enums.ResponseCodeEnum;
import com.quanxiaoha.xiaohaairobot.exception.BizException;
import jakarta.servlet.http.HttpServletRequest;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.core.MethodParameter;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.validation.BeanPropertyBindingResult;
import org.springframework.web.bind.MethodArgumentNotValidException;
import org.springframework.web.server.ResponseStatusException;

import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * {@link ApiExceptionHandler} 的单元测试 —— 把「错误响应体的形状」钉死。
 *
 * <p>⚠️ 这个形状是<b>前端契约</b>:前端读的是 {@code message} 字段,错误体必须保持
 * {@code timestamp/status/error/message/path} 这几个字段,不能因为加了个业务码就换形状。
 */
class ApiExceptionHandlerTests {

    private final ApiExceptionHandler handler = new ApiExceptionHandler();

    /** 造一个只会被问 method / requestURI 的请求 */
    private HttpServletRequest request() {
        HttpServletRequest request = mock(HttpServletRequest.class);
        when(request.getMethod()).thenReturn("GET");
        when(request.getRequestURI()).thenReturn("/v13/chats");
        return request;
    }

    @Test
    @DisplayName("业务异常 → 400 + 业务异常码,message 原样透传")
    void bizException() {
        BizException ex = new BizException(ResponseCodeEnum.CHAT_NOT_FOUND, HttpStatus.NOT_FOUND);

        ResponseEntity<Map<String, Object>> response = handler.handleBizException(ex, request());

        assertEquals(HttpStatus.NOT_FOUND, response.getStatusCode());
        Map<String, Object> body = response.getBody();
        assertEquals("20001", body.get("errorCode"));
        assertEquals("会话不存在", body.get("message"));
        assertEquals(404, body.get("status"));
        assertEquals("/v13/chats", body.get("path"));
    }

    @Test
    @DisplayName("业务异常没指定状态码 → 默认 400")
    void bizExceptionDefaultStatus() {
        BizException ex = new BizException(ResponseCodeEnum.PARAM_NOT_VALID);

        ResponseEntity<Map<String, Object>> response = handler.handleBizException(ex, request());

        assertEquals(HttpStatus.BAD_REQUEST, response.getStatusCode());
        assertEquals("10001", response.getBody().get("errorCode"));
    }

    @Test
    @DisplayName("服务端自己出问题的码 → 500(前端靠这个状态码决定要不要重试)")
    void serverSideFailureIs500() {
        // ⚠️ 「落盘/入库失败」和「合并失败」是**服务端**的问题,不是请求的问题 ——
        //    回 400 等于告诉前端「你的请求不对,别重试」,而这两件事重试一下多半就好了。
        //    前端的分片上传就是靠这个状态码区分「退避后重试」和「直接报错」的。
        BizException uploadFailed = new BizException(ResponseCodeEnum.UPLOAD_FILE_FAILED);
        BizException mergeFailed = new BizException(ResponseCodeEnum.CHUNK_MERGE_FAILED);

        assertEquals(HttpStatus.INTERNAL_SERVER_ERROR,
                handler.handleBizException(uploadFailed, request()).getStatusCode(),
                "落盘/入库失败是服务端的问题,该回 500");
        assertEquals(HttpStatus.INTERNAL_SERVER_ERROR,
                handler.handleBizException(mergeFailed, request()).getStatusCode(),
                "合并失败是服务端的问题,该回 500");
    }

    @Test
    @DisplayName("请求本身不对的码 → 400(重试多少次都是同一个结果)")
    void clientSideFailureIs400() {
        // ⚠️ 这几个是「用户的请求有问题」:文件太大、参数非法、会话和现有分片对不上。
        //    回 400 是对的 —— 前端看到 4xx 就不会再傻乎乎地重试了。
        BizException tooLarge = new BizException(ResponseCodeEnum.UPLOAD_FILE_TOO_LARGE);
        BizException paramInvalid = new BizException(ResponseCodeEnum.CHUNK_PARAM_INVALID);
        BizException conflict = new BizException(ResponseCodeEnum.CHUNK_CONFLICT);

        assertEquals(HttpStatus.BAD_REQUEST,
                handler.handleBizException(tooLarge, request()).getStatusCode());
        assertEquals(HttpStatus.BAD_REQUEST,
                handler.handleBizException(paramInvalid, request()).getStatusCode());
        assertEquals(HttpStatus.BAD_REQUEST,
                handler.handleBizException(conflict, request()).getStatusCode());
    }

    @Test
    @DisplayName("参数校验异常 → 400 + 字段级说明 + 参数错误码")
    void methodArgumentNotValid() throws NoSuchMethodException {
        // 造一个 @RequestBody 上的校验失败:字段 email 不合法
        MethodParameter parameter = new MethodParameter(
                ApiExceptionHandlerTests.class.getDeclaredMethod("sample", Sample.class), 0);
        Sample target = new Sample();
        target.setEmail("123124qq.com");
        BeanPropertyBindingResult bindingResult = new BeanPropertyBindingResult(target, "target");
        bindingResult.rejectValue("email", "invalid", "邮箱格式不正确");
        MethodArgumentNotValidException ex = new MethodArgumentNotValidException(parameter, bindingResult);

        ResponseEntity<Map<String, Object>> response = handler.handleMethodArgumentNotValid(ex, request());

        assertEquals(HttpStatus.BAD_REQUEST, response.getStatusCode());
        Map<String, Object> body = response.getBody();
        assertEquals("10001", body.get("errorCode"));
        String message = String.valueOf(body.get("message"));
        assertTrue(message.contains("email"), "应该点名出错的字段:" + message);
        assertTrue(message.contains("邮箱格式不正确"), "应该带出错的说明:" + message);
        assertTrue(message.contains("123124qq.com"), "应该带出当前值:" + message);
    }

    @Test
    @DisplayName("ResponseStatusException → 保留它自己的状态码和说明")
    void responseStatusException() {
        ResponseStatusException ex = new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, "模型没配 key");

        ResponseEntity<Map<String, Object>> response = handler.handleResponseStatus(ex, request());

        assertEquals(HttpStatus.SERVICE_UNAVAILABLE, response.getStatusCode());
        assertEquals("模型没配 key", response.getBody().get("message"));
    }

    @Test
    @DisplayName("错误响应恒为 application/json —— SSE 接口失败时 body 不能是空的")
    void errorResponseIsAlwaysJson() {
        // ⚠️ 这条钉的是「响应体写不出去」那个坑:SSE 接口(POST /chat/completion)失败时,
        //    浏览器发的 Accept 是 text/event-stream。不显式指定 contentType 的话,
        //    Spring 会按这个 Accept 找转换器 —— 没有能把 JSON 写进 text/event-stream 的,
        //    结果状态码还在、body 整个是空的,前端只能显示「HTTP 503」这种没有原因的提示。
        ResponseStatusException ex = new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, "模型没配 key");

        ResponseEntity<Map<String, Object>> response = handler.handleResponseStatus(ex, request());

        assertEquals(MediaType.APPLICATION_JSON, response.getHeaders().getContentType(),
                "错误响应必须显式声明 application/json,不能跟着请求的 Accept 走");
    }

    /** 只是给上面造 MethodParameter 用的占位方法 */
    @SuppressWarnings("unused")
    private void sample(Sample sample) {
    }

    /** 带 email 属性的测试 bean(BindingResult 要能读到它的当前值) */
    static class Sample {
        private String email;

        public String getEmail() {
            return email;
        }

        public void setEmail(String email) {
            this.email = email;
        }
    }
}
