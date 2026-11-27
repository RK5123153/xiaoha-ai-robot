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

    // ──────────── AI 智能客服(Markdown 问答文件)────────────
    /** 上传文件为空(没传文件,或者传了个 0 字节的) */
    UPLOAD_FILE_EMPTY("20003", "上传文件不能为空"),
    /** 文件类型不对(不是 .md 后缀) */
    ONLY_SUPPORT_MARKDOWN("20004", "仅支持 Markdown 文件（.md 后缀）"),
    /** 落盘或入库失败(IO 异常 / 数据库异常) */
    UPLOAD_FILE_FAILED("20005", "文件上传失败"),
    /** 文件超过大小上限 */
    UPLOAD_FILE_TOO_LARGE("20006", "文件超过大小上限"),
    /** 同样的文件已经传过了(按内容 SHA-256 判重) */
    MD_FILE_DUPLICATED("20007", "该 Markdown 文件已上传过，无需重复上传"),
    /** 文件内容不是文本(把二进制改了个 .md 后缀传上来的) */
    MD_FILE_NOT_TEXT("20008", "文件内容不是文本，只接受 Markdown 文件"),
    /** 问答文件不存在(改备注 / 删除时找不到) */
    MD_FILE_NOT_FOUND("20009", "问答文件不存在"),
    /** 问答文件正在处理中(待处理 / 向量化中)—— 这种状态不允许删除 */
    MD_FILE_CANT_DELETE("20010", "文件正在处理中，请等处理结束后再删除"),

    ;

    /** 异常码 */
    private String errorCode;

    /** 错误信息 */
    private String errorMessage;
}
