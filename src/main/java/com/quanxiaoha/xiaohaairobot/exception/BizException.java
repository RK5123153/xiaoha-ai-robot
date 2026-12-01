package com.quanxiaoha.xiaohaairobot.exception;

import lombok.Getter;
import lombok.Setter;
import org.springframework.http.HttpStatus;

/**
 * 业务异常 —— 「用户能做点什么把它改好」的那种错(参数不对、额度用完了、找不到资源)。
 *
 * <p>和「系统异常」的区别:业务异常是预期内的,记 WARN 甚至不记,错误信息可以原样回给用户;
 * 系统异常是意料之外的,记 ERROR,只给用户一句笼统说明(见 {@code ApiExceptionHandler})。
 *
 * <p>⚠️ 异常码来自 {@link BaseExceptionInterface}(通常是 {@code ResponseCodeEnum} 里的枚举项),
 * 别手写字符串 —— 散落的字符串迟早会写错一个字母。
 */
@Getter
@Setter
public class BizException extends RuntimeException {

    /** 异常码 */
    private String errorCode;

    /** 错误信息 */
    private String errorMessage;

    /** HTTP 状态码(默认 400;「找不到」是 404、「太频繁」是 429,按需覆盖) */
    private HttpStatus httpStatus = HttpStatus.BAD_REQUEST;

    public BizException(BaseExceptionInterface baseExceptionInterface) {
        // ⚠️ 必须调 super(errorMessage):不调的话 getMessage() 返回 null,
        //    日志里会打成「异常: BizException: null」,白丢一条有用的信息。
        super(baseExceptionInterface.getErrorMessage());
        this.errorCode = baseExceptionInterface.getErrorCode();
        this.errorMessage = baseExceptionInterface.getErrorMessage();
        // ⚠️ 状态码由异常码自己声明(见 BaseExceptionInterface#getHttpStatus):
        //    「服务端自己出问题的码」要给 500,前端才知道这错误值得退避后重试。
        this.httpStatus = baseExceptionInterface.getHttpStatus();
    }

    /** 直接给码和文案(临时用;正式的错误都该走枚举) */
    public BizException(String errorCode, String errorMessage) {
        super(errorMessage);
        this.errorCode = errorCode;
        this.errorMessage = errorMessage;
    }

    /** 指定 HTTP 状态码 */
    public BizException(BaseExceptionInterface baseExceptionInterface, HttpStatus httpStatus) {
        this(baseExceptionInterface);
        this.httpStatus = httpStatus;
    }
}
