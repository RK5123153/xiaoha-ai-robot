package com.quanxiaoha.xiaohaairobot.support;

import org.springframework.ai.content.Media;
import org.springframework.core.io.ByteArrayResource;
import org.springframework.core.io.ClassPathResource;
import org.springframework.core.io.FileSystemResource;
import org.springframework.http.MediaTypeFactory;
import org.springframework.util.MimeType;
import org.springframework.web.multipart.MultipartFile;

import java.io.IOException;
import java.net.URI;
import java.util.Locale;

/**
 * 图片来源解析 —— 把「一个字符串」或「一个上传文件」变成 Spring AI 的 {@link Media}。
 *
 * <p><b>为什么要单独抽一个类</b>:Spring AI 的 {@code Media} 有三种构造方式
 * (URL / classpath 资源 / 字节数组),而接口层要支持好几种图片来源,
 * 散在 controller 里会写一堆 if-else。这里统一收口,顺带做两件 controller 不该操心的事:
 * <ol>
 *   <li><b>推断 MIME 类型</b> —— 靠文件名后缀猜(jpg/png/webp/gif…)</li>
 *   <li><b>校验</b> —— 非图片类型直接报错;超大图片直接报错</li>
 * </ol>
 *
 * <p>⚠️ <b>为什么要校验 MIME 类型</b>:Spring AI 的 OpenAI 协议转换器只处理
 * {@code image/*} 的附件,遇到别的类型会<b>静默丢掉</b>(只打一行 INFO 日志),
 * 结果就是「图片没发出去,模型收到的只有一句文字」,排查起来非常费劲。
 * 所以在这里提前拦下来,把原因明确告诉调用方。
 */
public final class MediaSupport {

    private MediaSupport() {
    }

    /**
     * 单张图片的大小上限(字节)。
     *
     * <p>图片会先 base64 编码再放进请求体,体积膨胀约 1/3,
     * 超过 10MB 很多网关会直接拒(或者等很久才返回 413)。这里提前拦。
     */
    public static final long MAX_IMAGE_BYTES = 10L * 1024 * 1024;

    /** classpath 下内置示例图所在目录(不带前导斜杠) */
    private static final String DEFAULT_IMAGE_DIR = "images/";

    /**
     * 按「引用」解析图片。支持四种写法:
     * <ul>
     *   <li>{@code https://example.com/cat.jpg} —— 网络图片,由模型服务自己去拉</li>
     *   <li>{@code classpath:images/multimodal-test.jpg} —— classpath 资源</li>
     *   <li>{@code file:/tmp/cat.jpg} —— 本地文件</li>
     *   <li>{@code multimodal-test.jpg} —— 简写,等价于 {@code classpath:images/multimodal-test.jpg}</li>
     * </ul>
     *
     * @param ref 图片引用(不能为空)
     * @return 可直接挂到 UserMessage 上的 Media
     * @throws IllegalArgumentException 引用非法 / 不是图片 / 超过大小上限
     */
    public static Media fromReference(String ref) {
        if (ref == null || ref.isBlank()) {
            throw new IllegalArgumentException("图片引用不能为空");
        }
        String s = ref.trim();

        // 1) 网络图片:交给模型服务自己去拉(省得我们的服务器中转一遍大文件)
        if (s.startsWith("http://") || s.startsWith("https://")) {
            URI uri = URI.create(s);
            return new Media(guessMimeType(uri.getPath(), null), uri);
        }

        // 2) classpath 资源
        if (s.startsWith("classpath:")) {
            String path = s.substring("classpath:".length());
            ClassPathResource resource = new ClassPathResource(path);
            // ⚠️ 必须先检查存在性:Media 构造时读不到内容会抛 RuntimeException(FileNotFoundException),
            //    那是 500;而「图片路径写错了」是调用方能自己改的问题,应该是 400。
            if (!resource.exists()) {
                throw new IllegalArgumentException("classpath 里没有这个图片:" + path);
            }
            return new Media(guessMimeType(path, null), resource);
        }

        // 3) 本地文件
        if (s.startsWith("file:")) {
            String path = s.substring("file:".length());
            FileSystemResource resource = new FileSystemResource(path);
            if (!resource.exists()) {
                throw new IllegalArgumentException("本地文件不存在:" + path);
            }
            return new Media(guessMimeType(path, null), resource);
        }

        // 4) 简写:当成 classpath 下 images/ 目录里的文件
        ClassPathResource resource = new ClassPathResource(DEFAULT_IMAGE_DIR + s);
        if (!resource.exists()) {
            throw new IllegalArgumentException("classpath 里没有这个图片:images/" + s);
        }
        return new Media(guessMimeType(s, null), resource);
    }

    /**
     * 把上传的文件转成 Media。
     *
     * @param file 上传的图片(不能为空)
     * @throws IllegalArgumentException 文件为空 / 不是图片 / 超过大小上限
     */
    public static Media fromMultipart(MultipartFile file) {
        if (file == null || file.isEmpty()) {
            throw new IllegalArgumentException("上传的图片为空");
        }
        if (file.getSize() > MAX_IMAGE_BYTES) {
            throw new IllegalArgumentException(String.format(
                    "图片太大:%.1f MB,上限 %.0f MB", file.getSize() / 1024.0 / 1024.0,
                    MAX_IMAGE_BYTES / 1024.0 / 1024.0));
        }

        String contentType = file.getContentType();
        // 有些客户端会把 content-type 写成 application/octet-stream,这时改用文件名后缀猜
        boolean contentTypeUseless = contentType == null || contentType.isBlank()
                || "application/octet-stream".equalsIgnoreCase(contentType);
        MimeType mimeType = guessMimeType(file.getOriginalFilename(),
                contentTypeUseless ? null : contentType);

        byte[] bytes;
        try {
            bytes = file.getBytes();
        }
        catch (IOException e) {
            throw new IllegalArgumentException("读取上传文件失败:" + e.getMessage(), e);
        }
        // ByteArrayResource → Media 构造时会把内容读成 byte[] → OpenAI 协议转成 base64 data URL
        return new Media(mimeType, new ByteArrayResource(bytes));
    }

    /**
     * 推断图片的 MIME 类型。
     *
     * @param filename 文件名(用来按后缀猜)
     * @param declared 上报的类型(优先用;不可信时传 null)
     */
    private static MimeType guessMimeType(String filename, String declared) {
        if (declared != null && !declared.isBlank() && !"application/octet-stream".equalsIgnoreCase(declared)) {
            try {
                MimeType parsed = MimeType.valueOf(declared);
                if ("image".equals(parsed.getType())) {
                    return parsed;
                }
            }
            catch (IllegalArgumentException e) {
                // 类型串本身就不合法 → 落到下面的「按文件名猜」分支
            }
        }
        MimeType guessed = filename == null ? null
                : MediaTypeFactory.getMediaType(filename).orElse(null);
        if (guessed == null || !"image".equals(guessed.getType())) {
            throw new IllegalArgumentException(String.format(
                    "只支持图片(jpg/png/webp/gif/bmp),识别不出这个文件的类型:%s",
                    filename == null ? "(未知文件名)" : filename));
        }
        return guessed;
    }
}
