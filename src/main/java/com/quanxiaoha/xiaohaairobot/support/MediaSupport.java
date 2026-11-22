package com.quanxiaoha.xiaohaairobot.support;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.ai.content.Media;
import org.springframework.core.io.ByteArrayResource;
import org.springframework.core.io.ClassPathResource;
import org.springframework.core.io.Resource;
import org.springframework.core.io.FileSystemResource;
import org.springframework.http.MediaTypeFactory;
import org.springframework.util.MimeType;
import org.springframework.web.multipart.MultipartFile;

import java.io.IOException;
import java.net.URI;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.Base64;
import java.util.Locale;

/**
 * 图片来源解析 —— 把「一个字符串」或「一个上传文件」变成 Spring AI 的 {@link Media},顺带推断 MIME 类型、校验类型与大小。
 *
 * <p>⚠️ <b>必须校验 MIME 类型</b>:Spring AI 的 OpenAI 协议转换器只处理 {@code image/*} 的附件,遇到别的类型会<b>静默丢掉</b>(只打一行 INFO 日志),结果就是「图片没发出去,模型收到的只有一句文字」。
 */
public final class MediaSupport {

    private static final Logger log = LoggerFactory.getLogger(MediaSupport.class);

    private MediaSupport() {
    }

    /**
     * 单张图片的大小上限(字节)。
     *
     * <p>图片要 base64 编码进请求体,体积膨胀约 1/3,超过 10MB 很多网关会直接拒(或者等很久才返回 413)。
     */
    public static final long MAX_IMAGE_BYTES = 10L * 1024 * 1024;

    /** classpath 下内置示例图所在目录(不带前导斜杠) */
    private static final String DEFAULT_IMAGE_DIR = "images/";

    /**
     * 允许用 {@code file:} 读取的本地根目录。
     *
     * <p>⚠️ {@code file:} 分支的入参来自 HTTP 参数({@code ?image=file:/任意路径}),不限制根目录就是「任意本地文件读取」—— 文件内容会被 base64 后发给第三方模型厂商。
     */
    private static final Path ALLOWED_LOCAL_ROOT = Paths.get("./data").toAbsolutePath().normalize();

    /**
     * 图片大小上限检查(按资源探大小)。
     *
     * <p>⚠️ {@code file:} / {@code classpath:} 分支也要查大小,否则大图整个读进内存再 base64,能把堆撑爆。
     */
    private static void requireSize(Resource resource) {
        try {
            requireSize(resource.contentLength());
        }
        catch (IOException e) {
            // 读不到大小就不拦(交给后面的读取去报错),别因为一次探测失败把正常请求毙了
            log.debug("[media] 读不到图片大小,跳过大小检查: {}", e.getMessage());
        }
    }

    /** 图片大小上限检查 */
    private static void requireSize(long size) {
        if (size > MAX_IMAGE_BYTES) {
            throw new IllegalArgumentException(String.format(
                    "图片太大:%.1f MB,上限 %.0f MB", size / 1024.0 / 1024.0,
                    MAX_IMAGE_BYTES / 1024.0 / 1024.0));
        }
    }

    /**
     * 按「引用」解析图片。支持四种写法:{@code http(s)://} 网络图、{@code classpath:} 资源、{@code file:} 本地文件、简写(等价 {@code classpath:images/xxx})。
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

        // 网络图片:交给模型服务自己去拉(省得我们的服务器中转一遍大文件)
        if (s.startsWith("http://") || s.startsWith("https://")) {
            URI uri = URI.create(s);
            return new Media(guessMimeType(uri.getPath(), null), uri);
        }

        if (s.startsWith("classpath:")) {
            String path = s.substring("classpath:".length());
            ClassPathResource resource = new ClassPathResource(path);
            // ⚠️ 必须先检查存在性:Media 构造时读不到内容会抛 RuntimeException(那是 500),
            //    而「图片路径写错了」是调用方能自己改的问题,应该是 400。
            if (!resource.exists()) {
                throw new IllegalArgumentException("classpath 里没有这个图片:" + path);
            }
            requireSize(resource);
            return new Media(guessMimeType(path, null), resource);
        }

        // ⚠️ 必须限制在允许的根目录内,否则等于开了一个「任意本地文件读取」的口子
        if (s.startsWith("file:")) {
            String path = s.substring("file:".length());
            Path resolved = Paths.get(path).toAbsolutePath().normalize();
            if (!resolved.startsWith(ALLOWED_LOCAL_ROOT)) {
                throw new IllegalArgumentException(String.format(
                        "本地图片只允许从 %s 目录下读(防任意文件读取)", ALLOWED_LOCAL_ROOT));
            }
            FileSystemResource resource = new FileSystemResource(resolved);
            if (!resource.exists()) {
                throw new IllegalArgumentException("本地文件不存在:" + path);
            }
            requireSize(resource);
            return new Media(guessMimeType(path, null), resource);
        }

        // 简写:当成 classpath 下 images/ 目录里的文件
        ClassPathResource resource = new ClassPathResource(DEFAULT_IMAGE_DIR + s);
        if (!resource.exists()) {
            throw new IllegalArgumentException("classpath 里没有这个图片:images/" + s);
        }
        requireSize(resource);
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
     * 把 {@link Media} 转成「可以直接发给厂商」的图片引用。
     *
     * <p>本地图片({@code data} 是 byte[])→ base64 data URL({@code data:image/jpeg;base64,...});网络图片({@code data} 是 URI)→ 原样返回,让厂商自己去拉。
     */
    public static String toDataUrl(Media media) {
        Object data = media.getData();
        if (data instanceof byte[] bytes) {
            return "data:" + media.getMimeType() + ";base64,"
                    + Base64.getEncoder().encodeToString(bytes);
        }
        if (data instanceof URI uri) {
            return uri.toString();
        }
        return String.valueOf(data);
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
