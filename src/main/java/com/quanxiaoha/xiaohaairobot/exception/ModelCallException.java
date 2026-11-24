package com.quanxiaoha.xiaohaairobot.exception;

/**
 * 调用模型失败(厂商那边报错)—— 消息是<b>已经整理好的中文说明</b>,可以直接端给用户看。
 *
 * <p>为什么不让厂商的原始异常直接冒出去:厂商的报错长这样
 * {@code 400: {"type":"error","error":{"type":"invalid_request_error","message":"invalid params, unknown model 'x' (2013)"},"request_id":"..."}}
 * —— 里面真正有用的只有 {@code message} 那一段,其余是给机器看的;而全局异常处理器对
 * 「不认识的异常」一律回一句「服务器内部错误,请稍后再试」,用户拿到的等于没信息。
 *
 * <p>本类就是那层「翻译」:由发起调用的一方把厂商报错 + 上下文(用的哪个模型、哪些模型可用)
 * 整理成一句话,再包进本类。
 */
public class ModelCallException extends RuntimeException {

    /**
     * @param message 已经整理好的中文说明
     * @param cause   厂商的原始异常(留着进日志,别丢)
     */
    public ModelCallException(String message, Throwable cause) {
        super(message, cause);
    }
}
