package com.quanxiaoha.xiaohaairobot.enums;

import com.quanxiaoha.xiaohaairobot.exception.BaseExceptionInterface;
import lombok.AllArgsConstructor;
import lombok.Getter;

/**
 * 响应异常码 —— 业务错误的「总目录」。
 *
 * <p>码段约定(自己往后排,别乱改已经发出去的码):
 * <ul>
 *   <li>1xxxx —— 通用异常(系统级:参数不合法、服务内部错误……)</li>
 *   <li>2xxxx —— 业务异常(具体业务:额度、状态、权限……)</li>
 * </ul>
 *
 * <p>⚠️ 加新码时<b>只加枚举项</b>,别改老码的文案 —— 前端可能已经按老文案做提示了。
 */
@Getter
@AllArgsConstructor
public enum ResponseCodeEnum implements BaseExceptionInterface {

    // ──────────── 通用异常状态码 ────────────
    /** 系统内部错误(兜底;细节只进日志,不回给用户) */
    SYSTEM_ERROR("10000", "出错啦，后台小哥正在努力修复中..."),
    /** 参数不合法 */
    PARAM_NOT_VALID("10001", "参数错误"),

    // ──────────── 业务异常状态码 ────────────
    /** 会话不存在(或已被软删) */
    CHAT_NOT_FOUND("20001", "会话不存在"),
    /** 翻页游标非法(被改坏 / 来自别的会话)—— 前端要从第一页重新开始 */
    CURSOR_INVALID("20002", "游标无效，请从第一页重新开始"),

    ;

    /** 异常码 */
    private String errorCode;

    /** 错误信息 */
    private String errorMessage;
}
