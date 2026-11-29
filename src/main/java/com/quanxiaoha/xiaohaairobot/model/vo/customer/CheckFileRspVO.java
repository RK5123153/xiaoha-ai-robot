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
 *   needMerge = true                       → 分片都传齐了、但还没合并:直接去调合并接口(不用再传片)
 *   needUpload = false, needMerge = false  → 秒传成功,内容已经在知识库里,一个字节都不用传
 *   needUpload = true,  已传片数 &lt; 总片数 → 断点续传:只传 uploadedChunks 里没有的那些片
 *   needUpload = true,  没有任何记录      → 从头传
 * </pre>
 *
 * <p>⚠️ <b>{@code needMerge} 是必须有的一栏</b>:「分片传完了、但合并那一步没做成」
 * 是一个真实存在的中间状态(客户端在「传完最后一片」和「调合并」之间刷新/断网了)。
 * 没有它的时候,前端看到 {@code needUpload=false} 就会当成秒传直接收工 ——
 * 而文件其实<b>还没进知识库</b>,用户在列表里怎么刷都找不到它(这个坑踩过)。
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
     *
     * <p>⚠️ <b>它为 false 不代表「什么都不用做」</b> —— 还要看 {@code needMerge}:
     * 片都传齐了但没合并时,它同样是 false,可文件其实还没进知识库。
     */
    private Boolean needUpload;

    /**
     * 分片是不是<b>已经传齐、只差合并</b>了。
     *
     * <p>⚠️ <b>为什么要有这一栏</b>:「最后一片传完了」和「合并请求发出去了」是两个动作,
     * 中间隔着一次网络往返。客户端在这中间刷新一下/断个网,就会留下一个
     * 「<b>片全在、但从没合并</b>」的会话 —— 文件<b>不在知识库里</b>。
     * <p>这时候如果只报 {@code needUpload=false},前端会以为「秒传成功」直接收工,
     * 文件就永远进不了知识库(用户表现为「上传成功了,列表里却查不到」)。
     * <p>所以这一栏明确告诉前端:<b>去调合并接口</b>(合并是幂等的,调多少次都安全)。
     *
     * <p>⚠️ <b>只有「有会话、片全齐、还没合并」时才是 true</b>;
     * 其余情况一律 false(没有会话 / 还没传齐 / 已经合并过了)。
     */
    private Boolean needMerge;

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
