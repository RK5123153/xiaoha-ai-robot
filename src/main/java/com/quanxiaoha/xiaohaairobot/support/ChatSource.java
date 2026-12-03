package com.quanxiaoha.xiaohaairobot.support;

/**
 * 联网搜索的一条来源 —— 标题 + 链接。
 *
 * <p>厂商返回来源的位置和格式各不相同(Anthropic 协议挂在响应的 {@code web-search-results} 上,
 * OpenAI 兼容协议挂在 {@code annotations} 上),这里统一成一种形状:
 * SSE 层、前端、日志都不用知道底下是哪个协议。
 *
 * @param title 来源标题(厂商没给就是空串)
 * @param url   来源链接(厂商没给就是空串)
 */
public record ChatSource(String title, String url) {
}
