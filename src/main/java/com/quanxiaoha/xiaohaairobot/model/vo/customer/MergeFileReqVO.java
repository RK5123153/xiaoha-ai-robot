package com.quanxiaoha.xiaohaairobot.model.vo.customer;

import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

/**
 * 「分片合并」的入参 —— 告诉后端「这个 MD5 的分片都传完了,拼起来吧」。
 */
@Data
@AllArgsConstructor
@NoArgsConstructor
@Builder
public class MergeFileReqVO {

    /**
     * 文件内容的 MD5(十六进制,32 位)—— 用来定位上传会话。
     *
     * <p>⚠️ <b>大小写不敏感</b>:后端统一转成小写再查库。
     */
    private String fileMd5;

    /** 所属知识库 ID;null = 默认知识库 */
    private Long kbId;
}
