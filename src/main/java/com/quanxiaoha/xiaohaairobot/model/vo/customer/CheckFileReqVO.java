package com.quanxiaoha.xiaohaairobot.model.vo.customer;

import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Pattern;
import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

/**
 * 「文件检查」(秒传 / 断点续传)的入参 —— 前端切割分片之前先拿文件 MD5 来问一句。
 *
 * <p>后端拿到 MD5 之后能回答三件事:
 * <ul>
 *   <li>这个内容<b>已经在库里了</b> → 秒传,前端一个字节都不用传;</li>
 *   <li>有个上传会话<b>传到一半</b> → 断点续传,前端只补传缺的那几片;</li>
 *   <li>什么都没有 → 从头传。</li>
 * </ul>
 */
@Data
@AllArgsConstructor
@NoArgsConstructor
@Builder
public class CheckFileReqVO {

    /**
     * 文件内容的 MD5(十六进制,32 位)—— 前端在浏览器里算好后传上来。
     *
     * <p>⚠️ <b>大小写不敏感</b>:前端可能传大写,后端统一转成小写再查库
     * (库里存的是小写)—— 不转的话「大写 MD5」永远匹配不上,秒传形同虚设。
     *
     * <p>⚠️ <b>格式必须校验</b>:这一列在数据库里是 {@code varchar(32)},
     * 传个 64 位的长串进去会直接抛数据库错误(一个坏请求变成 500)。
     * 在入口处挡住,前端拿到的是一句「MD5 格式不对」。
     */
    @NotBlank(message = "文件 MD5 不能为空")
    @Pattern(regexp = "^[0-9a-fA-F]{32}$", message = "文件 MD5 必须是 32 位十六进制字符串")
    private String fileMd5;

    /**
     * 所属知识库 ID;null = 默认知识库。
     *
     * <p>⚠️ <b>只影响「断点续传」,不影响「秒传」</b>:断点续传要精确落到同一个知识库的
     * 那个上传会话上(传到 A 库的会话不能被 B 库接着传);秒传是全局的 —— 内容判重
     * 本来就是全局的(见 {@code AiCustomerServiceMdStorageMapper#selectByMd5})。
     */
    private Long kbId;
}
