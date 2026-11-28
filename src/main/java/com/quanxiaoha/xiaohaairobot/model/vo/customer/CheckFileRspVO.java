package com.quanxiaoha.xiaohaairobot.model.vo.customer;

import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

import java.util.List;

/**
 * 「文件检查」(秒传 / 断点续传)的出参。
 *
 * <p>前端拿到它就知道下一步该干什么:
 * <pre>
 *   needUpload = false            → 秒传成功,直接走「上传完成」那一步,一个字节都不用传
 *   needUpload = true,  已传片数 &lt; 总片数 → 断点续传:只传 uploadedChunks 里没有的那些片
 *   needUpload = true,  没有任何记录      → 从头传
 * </pre>
 */
@Data
@AllArgsConstructor
@NoArgsConstructor
@Builder
public class CheckFileRspVO {

    /**
     * 这个文件在系统里<b>有没有记录</b>(知识库文件表 / 上传会话表,任一命中就是 true)。
     *
     * <p>⚠️ 它和 {@code needUpload} 不是一回事:「有记录」不等于「要重新传」——
     * 秒传命中时两者分别是 true 和 false。
     */
    private Boolean exists;

    /**
     * 还有没有分片需要上传。
     *
     * <p>⚠️ <b>语义是「还有片没传」,不是「这个文件在不在」</b>:
     * 断点续传时它是 true(还有几片要补),但 {@code uploadedChunks} 里已经有传好的那些片了。
     */
    private Boolean needUpload;

    /**
     * <b>已经传成功</b>的分片序号(从 0 开始,升序)—— 前端只补传这里面没有的片。
     *
     * <p>⚠️ <b>永远是列表,不会是 null</b>:前端可以直接遍历,不用先判空
     * (判空漏了就是 NPE,或者「空数组」和「null」两种分支在前端各写一遍)。
     */
    private List<Integer> uploadedChunks;

    /**
     * 总分片数 —— 前端拿它和 {@code uploadedChunks} 的个数一比,就知道还差几片。
     *
     * <p>⚠️ <b>没有上传会话时是 null</b>(前端自己切的,它自己知道总数)。
     */
    private Integer totalChunks;

    /**
     * 上传会话 ID —— 前端回传它,就能锁定「是哪一次上传」。
     *
     * <p>⚠️ <b>没有会话时是 null</b>(还没开始传,没有会话可锁)。
     */
    private String uploadId;
}
