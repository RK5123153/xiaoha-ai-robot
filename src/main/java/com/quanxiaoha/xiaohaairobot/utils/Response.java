package com.quanxiaoha.xiaohaairobot.utils;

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
 * <p>失败不走这里 —— 错误统一抛异常,由 {@code ApiExceptionHandler} 转成错误体。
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

    /** 成功,带数据 */
    public static <T> Response<T> success(T data) {
        Response<T> response = new Response<>();
        response.setData(data);
        return response;
    }
}
