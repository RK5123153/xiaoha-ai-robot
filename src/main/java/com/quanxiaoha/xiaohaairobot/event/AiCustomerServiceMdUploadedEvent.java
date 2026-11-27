package com.quanxiaoha.xiaohaairobot.event;

/**
 * 「Markdown 问答文件上传完成」事件 —— 发布者是上传接口,订阅者是向量化那摊事。
 *
 * <p>⚠️ <b>事件只描述「发生了什么」,不带「该怎么做」</b>:
 * 发布方不关心谁会处理这条事件,订阅方也不需要知道事件是从哪个接口发出来的 ——
 * 两边只靠这一个类对齐契约。以后再加「上传后发通知」「上传后统计字数」,
 * 只要多写一个订阅者,发布方一行都不用改。
 *
 * <p>⚠️ <b>用 record 而不是可变的 POJO</b>:事件会跨线程传(发布在 HTTP 线程,
 * 处理在向量化线程),不可变就不会出现「还没处理完,字段被谁改了」这种事。
 *
 * @param mdStorageId      刚落库的文件 ID —— 订阅方凭它去领任务
 * @param filePath         文件相对存储根目录的路径(给日志看;真正处理时以库里的记录为准)
 * @param originalFileName 运营上传时的原始文件名(给日志看)
 */
public record AiCustomerServiceMdUploadedEvent(Long mdStorageId, String filePath, String originalFileName) {
}
