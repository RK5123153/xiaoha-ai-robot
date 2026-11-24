package com.quanxiaoha.xiaohaairobot.exception;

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
}
