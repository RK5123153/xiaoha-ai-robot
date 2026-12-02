package com.quanxiaoha.xiaohaairobot.event;

/**
 * 「知识库文件已就绪」事件 —— 发布者是把文件放进知识库的那摊事,订阅者是向量化。
 *
 * <p>⚠️ <b>为什么不叫「上传完成」</b>:这个事件有两处会发 ——
 * <ul>
 *   <li><b>刚上传完</b>:文件刚落库,还没切分、没向量化;</li>
 *   <li><b>改了切分参数之后重新切分</b>:文件早就在库里了,
 *       只是要按新参数重来一遍(见 {@code CustomerService#reVectorize})。</li>
 * </ul>
 * 两种情况对订阅方是一回事 —— 「这个文件该去切分 + 向量化了」,
 * 所以事件名说的是<b>状态</b>而不是<b>来路</b>:叫「上传完成」的话,
 * 重新切分那次就是在撒谎,而撒谎的命名迟早把下一个人带沟里。
 *
 * <p>⚠️ <b>事件只描述「发生了什么」,不带「该怎么做」</b>:
 * 发布方不关心谁会处理这条事件,订阅方也不需要知道事件是从哪个接口发出来的 ——
 * 两边只靠这一个类对齐契约。以后再加「入库后发通知」「入库后统计字数」,
 * 只要多写一个订阅者,发布方一行都不用改。
 *
 * <p>⚠️ <b>用 record 而不是可变的 POJO</b>:事件会跨线程传(发布在 HTTP 线程,
 * 处理在向量化线程),不可变就不会出现「还没处理完,字段被谁改了」这种事。
 *
 * @param mdStorageId      文件 ID —— 订阅方凭它去领任务
 * @param filePath         文件相对存储根目录的路径(给日志看;真正处理时以库里的记录为准)
 * @param originalFileName 运营上传时的原始文件名(给日志看)
 */
public record AiCustomerServiceMdReadyEvent(Long mdStorageId, String filePath, String originalFileName) {
}
