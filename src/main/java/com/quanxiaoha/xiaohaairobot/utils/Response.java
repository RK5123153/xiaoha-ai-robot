package com.quanxiaoha.xiaohaairobot.utils;

import com.quanxiaoha.xiaohaairobot.exception.BaseExceptionInterface;
import com.quanxiaoha.xiaohaairobot.exception.BizException;
import lombok.Data;

import java.io.Serializable;

/**
 * 统一响应体 —— 新接口统一用这个包一层,前端拿到的形状永远一样。
 *
 * <p>⚠️ <b>老接口(/v2/ai/**、/ai/** 等)没有改成这个形状</b>:前端已经按现在的形状写好了
 * (聊天接口返回的是纯文本、SSE,错误体是 Spring 默认的
 * {@code timestamp/status/error/message/path}),改了就对不上。
 * 所以这套统一响应只用在<b>新加的接口</b>上(比如 /v13/**),老接口保持原样。
 *
 * @param <T> 业务数据类型
 */
@Data
public class Response<T> implements Serializable {

    /** 是否成功,默认为 true */
    private boolean success = true;

    /** 响应消息(失败时是给用户看的中文说明) */
    private String message;

    /** 异常码(失败时才有) */
    private String errorCode;

    /** 响应数据 */
    private T data;

    // =================================== 成功响应 ===================================

    /** 成功,无数据 */
    public static <T> Response<T> success() {
        return new Response<>();
    }

    /** 成功,带数据 */
    public static <T> Response<T> success(T data) {
        Response<T> response = new Response<>();
        response.setData(data);
        return response;
    }

    // =================================== 失败响应 ===================================

    /** 失败(没有原因) */
    public static <T> Response<T> fail() {
        Response<T> response = new Response<>();
        response.setSuccess(false);
        return response;
    }

    /** 失败,只给一句说明 */
    public static <T> Response<T> fail(String errorMessage) {
        Response<T> response = new Response<>();
        response.setSuccess(false);
        response.setMessage(errorMessage);
        return response;
    }

    /** 失败,给码 + 说明 */
    public static <T> Response<T> fail(String errorCode, String errorMessage) {
        Response<T> response = new Response<>();
        response.setSuccess(false);
        response.setErrorCode(errorCode);
        response.setMessage(errorMessage);
        return response;
    }

    /** 失败,来自业务异常 */
    public static <T> Response<T> fail(BizException bizException) {
        Response<T> response = new Response<>();
        response.setSuccess(false);
        response.setErrorCode(bizException.getErrorCode());
        response.setMessage(bizException.getErrorMessage());
        return response;
    }

    /** 失败,来自异常码枚举 */
    public static <T> Response<T> fail(BaseExceptionInterface baseExceptionInterface) {
        Response<T> response = new Response<>();
        response.setSuccess(false);
        response.setErrorCode(baseExceptionInterface.getErrorCode());
        response.setMessage(baseExceptionInterface.getErrorMessage());
        return response;
    }
}
