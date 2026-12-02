package com.quanxiaoha.xiaohaairobot.enums;

import com.quanxiaoha.xiaohaairobot.exception.BaseExceptionInterface;
import lombok.Getter;
import org.springframework.http.HttpStatus;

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
 *
 * <p>⚠️ <b>状态码是给客户端的说明书</b>:默认 400(「你的请求不对,重试没用」),
 *    只有服务端自己出问题的码({@code httpStatus} 显式给 500)才让前端重试 ——
 *    详见 {@link BaseExceptionInterface#getHttpStatus()}。
 */
@Getter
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
    /** 文件类型不对(不是 .md 后缀)—— ⚠️ 已废弃:现在支持多格式,见 {@link #UNSUPPORTED_FILE_TYPE} */
    ONLY_SUPPORT_MARKDOWN("20004", "仅支持 Markdown 文件（.md 后缀）"),
    /** 落盘或入库失败(IO 异常 / 数据库异常) */
    UPLOAD_FILE_FAILED("20005", "文件上传失败", HttpStatus.INTERNAL_SERVER_ERROR),
    /** 文件超过大小上限 */
    UPLOAD_FILE_TOO_LARGE("20006", "文件超过大小上限"),
    /** 同样的文件已经传过了(按内容 SHA-256 判重) */
    MD_FILE_DUPLICATED("20007", "该 Markdown 文件已上传过，无需重复上传"),
    /** 文件内容不是文本(把二进制改了个 .md 后缀传上来的)—— ⚠️ 已废弃:见 {@link #FILE_NOT_TEXT} */
    MD_FILE_NOT_TEXT("20008", "文件内容不是文本，只接受 Markdown 文件"),
    /** 问答文件不存在(改备注 / 删除时找不到) */
    MD_FILE_NOT_FOUND("20009", "问答文件不存在"),
    /** 问答文件正在处理中(待处理 / 向量化中)—— 这种状态不允许删除 */
    MD_FILE_CANT_DELETE("20010", "文件正在处理中，请等处理结束后再删除"),

    // ──────────── AI 智能客服(大文件分片上传)────────────
    /** 找不到这次上传(没有会话,或者会话已经过期被清理了) */
    CHUNK_SESSION_NOT_FOUND("20011", "上传会话不存在或已过期，请重新上传"),
    /** 分片还没传完就要合并 */
    CHUNK_INCOMPLETE("20012", "分片还没传完，无法合并"),
    /** 合并分片失败(读分片 / 写文件出错) */
    CHUNK_MERGE_FAILED("20013", "分片合并失败，请重试", HttpStatus.INTERNAL_SERVER_ERROR),
    /** 合并后校验不通过(MD5 / 文件大小和前端给的对不上)—— 说明分片传错了或传漏了 */
    CHUNK_CHECKSUM_MISMATCH("20014", "分片校验不通过（内容对不上），请重新上传"),
    /** 分片参数不合法(分片序号越界、片大小非法等) */
    CHUNK_PARAM_INVALID("20015", "分片参数不合法"),
    /** 这一片和同一次上传里已有的分片信息对不上(总片数 / 文件大小变了) */
    CHUNK_CONFLICT("20016", "分片信息与已有上传会话不一致，请重新开始上传"),
    /** 想删一个「已经合并进知识库」的上传会话 —— 该删的是知识库文件,不是会话 */
    UPLOAD_ALREADY_MERGED("20017", "该上传已合并进知识库，请删除知识库文件"),
    /** 问答文件正在处理中 —— 这种状态不允许重建向量(会被处理两遍) */
    MD_FILE_CANT_RE_VECTOR("20018", "文件正在处理中，请等处理结束后再重新切分"),
    /** 文件格式不支持(知识库现在收 Markdown / PDF / Word / TXT) */
    UNSUPPORTED_FILE_TYPE("20019", "不支持的文件格式，仅支持 Markdown（.md）、PDF（.pdf）、Word（.doc/.docx）、TXT（.txt）"),
    /** 文件内容和扩展名对不上(比如把 .docx 改名成 .pdf 传上来) */
    FILE_CONTENT_MISMATCH("20020", "文件内容和扩展名对不上，请确认文件格式"),
    /** 文本格式(.md/.txt)的内容不是文本 —— 把二进制改个后缀传上来了 */
    FILE_NOT_TEXT("20021", "文件内容不是文本，请确认文件格式"),

    ;

    /** 异常码 */
    private final String errorCode;

    /** 错误信息 */
    private final String errorMessage;

    /**
     * 这个异常该回什么 HTTP 状态码。
     *
     * <p>⚠️ <b>只有「服务端自己出的问题」才给 500</b>(磁盘 IO 失败、数据库抖了一下):
     *    前端靠这个状态码决定「要不要重试」——
     *    4xx = 你的请求不对,再发一次还是这个结果(前端不重试,直接告诉你哪儿不对);
     *    5xx = 服务端抖了一下,重试多半就好了(前端退避后重试)。
     */
    private final HttpStatus httpStatus;

    /** 默认 400(「请求本身不对」) */
    ResponseCodeEnum(String errorCode, String errorMessage) {
        this(errorCode, errorMessage, HttpStatus.BAD_REQUEST);
    }

    /** 显式指定状态码 */
    ResponseCodeEnum(String errorCode, String errorMessage, HttpStatus httpStatus) {
        this.errorCode = errorCode;
        this.errorMessage = errorMessage;
        this.httpStatus = httpStatus;
    }
}
