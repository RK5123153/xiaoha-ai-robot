package com.quanxiaoha.xiaohaairobot.enums;

import lombok.AllArgsConstructor;
import lombok.Getter;

/**
 * 文件管理列表的状态 —— <b>知识库文件和上传会话共用的一套状态码</b>。
 *
 * <p>⚠️ <b>为什么要有这一套</b>:文件管理列表里现在有两种行 ——
 *    知识库文件({@code t_ai_customer_service_md_storage})和还没合并完的上传会话
 *    ({@code t_ai_customer_service_file_storage})。两张表<b>各自有一套状态码</b>,
 *    同一个数字指两种意思(0 在前者是「待处理」,在后者是「上传中」)——
 *    前端每判一次状态都得先问一句「这行是哪来的」,判错就是显示错的标签、
 *    甚至删错东西(把待处理的文件当上传中删了)。
 * 这里定一套<b>列表专用</b>的状态码,两种行都换算成它:
 * <pre>
 *   0 上传中   —— 上传会话:分片还在传 / 片齐了还没合并
 *   1 待处理   —— 知识库文件:刚落库,等着切分
 *   2 向量化中 —— 知识库文件:正在切分 + 调 embedding
 *   3 已完成   —— 知识库文件:切分和向量化都成功了
 *   4 失败     —— 两边都可能有(向量化失败 / 合并校验失败)
 * </pre>
 *
 * <p>⚠️ <b>这套码只用于接口出入参,和数据库里的码值不是一回事</b>:
 *    知识库文件的状态码是 0-3(见 {@link AiCustomerServiceMdStatusEnum}),
 *    上传会话的状态码是 0-4(见 {@link AiCustomerServiceFileStatusEnum})。
 *    换算在 SQL 里做(见 {@code CustomerServiceFileListMapper})。
 *
 * <p>⚠️ <b>码值和前端是一份约定</b>:前端表格的状态标签、状态筛选下拉框都按这套码走,
 *    改这里的码值就得同步改前端(不然筛选框选「上传中」会筛出别的东西)。
 */
@Getter
@AllArgsConstructor
public enum FileListStatusEnum {

    /** 上传中 —— 上传会话:分片还在传,或者片齐了还没合并 */
    UPLOADING(0, "上传中"),
    /** 待处理 —— 知识库文件:刚落库,等着后台切分 */
    PENDING(1, "待处理"),
    /** 向量化中 —— 知识库文件:正在切分 + 调 embedding 接口 */
    VECTORIZING(2, "向量化中"),
    /** 已完成 —— 知识库文件:切分和向量化都成功了 */
    COMPLETED(3, "已完成"),
    /** 失败 —— 知识库文件(向量化失败)或上传会话(合并校验失败) */
    FAILED(4, "失败");

    /** 状态码 */
    private final Integer code;

    /** 中文说明 */
    private final String description;

    /**
     * 按码值找枚举 —— 读列表时用。
     *
     * @param code 状态码
     * @return 对应的枚举;认不出来返回 null
     */
    public static FileListStatusEnum of(Integer code) {
        if (code == null) {
            return null;
        }
        for (FileListStatusEnum status : values()) {
            if (status.code.equals(code)) {
                return status;
            }
        }
        return null;
    }

    /**
     * 知识库文件的状态码 → 列表状态码。
     *
     * <p>⚠️ <b>这是「+1」不是查表</b>:知识库文件的状态码是 0待处理/1向量化中/2已完成/3失败,
     *    列表里统一往后挪一位(0 让给「上传中」)—— 4 种状态连着排,加一种不用改映射表。
     *
     * @param mdStatus 知识库文件的状态码
     * @return 列表状态码
     */
    public static int ofMdStatus(Integer mdStatus) {
        return (mdStatus == null) ? FAILED.code : mdStatus + 1;
    }

    /**
     * 上传会话的状态码 → 列表状态码。
     *
     * <p>⚠️ <b>只认两种</b>:「上传中」(0)和「失败」(4)。
     *    其余状态(待处理/向量化中/已完成)的会话都已经合并进知识库了,
     *    在列表里由知识库文件那行代表,会话本身不再单独列一行。
     *
     * @param uploadStatus 上传会话的状态码
     * @return 列表状态码
     */
    public static int ofUploadStatus(Integer uploadStatus) {
        return (uploadStatus != null && uploadStatus == AiCustomerServiceFileStatusEnum.UPLOADING.getCode())
                ? UPLOADING.code
                : FAILED.code;
    }
}
