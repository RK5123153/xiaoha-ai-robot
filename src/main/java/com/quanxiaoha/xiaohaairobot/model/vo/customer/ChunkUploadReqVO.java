package com.quanxiaoha.xiaohaairobot.model.vo.customer;

import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

/**
 * 「分片上传」的入参 —— 一片文件 + 描述这个文件的元信息。
 *
 * <p>⚠️ <b>分片本身走 multipart,元信息走表单字段</b>:文件是二进制,元信息是文本,
 * 混在一个 JSON 里就得 base64,大文件会白白多占三分之一体积。
 */
@Data
@AllArgsConstructor
@NoArgsConstructor
@Builder
public class ChunkUploadReqVO {

    /**
     * 文件内容的 MD5(十六进制,32 位)—— 前端在浏览器里算好后传上来。
     *
     * <p>⚠️ <b>大小写不敏感</b>:后端统一转成小写再查库(库里存的是小写)。
     */
    private String fileMd5;

    /**
     * 分片序号 —— <b>从 0 开始</b>(和前端切片的下标一致)。
     *
     * <p>⚠️ 差一位的后果:前端把第 0 片重传一遍、把最后一片漏掉 ——
     * 合并出来的文件大小可能刚好对得上,内容却是乱的。
     */
    private Integer chunkNumber;

    /** 总分片数(必须 &gt; 0) */
    private Integer totalChunks;

    /** 整个文件的大小(字节,必须 &gt; 0)—— 合并后用来核对总大小 */
    private Long fileSize;

    /** 每个分片的大小(字节,必须 &gt; 0)—— 合并后用来核对总大小 */
    private Long chunkSize;

    /**
     * 原始文件名(比如「常见问题.md」)—— 合并时落盘成什么、登记进知识库时叫什么。
     *
     * <p>⚠️ <b>只作展示</b>:磁盘上的文件名是服务端生成的 UUID,不拼用户输入
     * (原始文件名可能带 {@code ../},拼进落盘路径就是路径穿越漏洞)。
     */
    private String fileName;

    /** 所属知识库 ID;null = 默认知识库 */
    private Long kbId;
}
