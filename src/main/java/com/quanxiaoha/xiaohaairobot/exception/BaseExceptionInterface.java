package com.quanxiaoha.xiaohaairobot.exception;

import org.springframework.http.HttpStatus;

/**
 * 通用异常接口 —— 异常码 + 错误信息的「契约」。
 *
 * <p>让异常码能来自枚举({@code ResponseCodeEnum})而不是散落在代码里的字符串常量,
 * 写错一个码在编译期就能发现。
 */
public interface BaseExceptionInterface {

    /** 异常码(业务上约定的数字串,比如 "10001") */
    String getErrorCode();

    /** 错误信息(给用户看的中文说明) */
    String getErrorMessage();

    /**
     * 这个异常该回什么 HTTP 状态码。
     *
     * <p>默认 400 —— 「请求本身不对,再发一次也一样」(参数非法、文件太大、会话冲突……)。
     *
     * <p>⚠️ <b>但有些异常本质上是服务端自己出的问题</b>(磁盘 IO 失败、数据库抖了一下):
     *    那种该回 500。前端就是靠这个状态码判断「值不值得重试」的 ——
     *    看到 4xx 它知道「再试一百次也是这个结果,别浪费用户的时间」,
     *    看到 5xx 才知道「这是服务端抖了一下,重试一下多半就好了」。
     *    <b>状态码就是给客户端的说明书,别让文案和状态码互相打脸</b>
     *    (比如「分片合并失败,请重试」配一个 400,客户端读到的却是「别重试」)。
     *
     * @return HTTP 状态码
     */
    default HttpStatus getHttpStatus() {
        return HttpStatus.BAD_REQUEST;
    }
}
