package com.quanxiaoha.xiaohaairobot.support;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.core.io.ByteArrayResource;
import org.springframework.core.io.Resource;
import org.springframework.http.client.JdkClientHttpRequestFactory;
import org.springframework.stereotype.Component;
import org.springframework.web.client.RestClient;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.time.Duration;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;

/**
 * 生成产物(图 / 音频 / 视频)的落盘仓库。
 *
 * <p><b>为什么落盘</b>:厂商返回的都是 OSS <b>签名链接</b>,实测<b>只有 24 小时有效期</b>
 * ({@code ?Expires=...&Signature=...})。直接把它返回给前端,第二天的产物就全变成 404 ——
 * 用户的聊天记录里全是裂图/失效音频。所以生成完立刻下载存本地,对外只暴露我们自己的链接。
 *
 * <p><b>为什么合并成一个类</b>:之前图片、音频、视频各有一个 Store,
 * 三个类的 {@code load()} / {@code storageDir()} / 常量 / 构造逻辑**逐字相同**
 * (约 170 行逐字重复)。差异只有「子目录」「默认扩展名」「日志前缀」,
 * 这三个用参数表达就够了。
 *
 * <p><b>目录结构</b>:{@code app.media.storage-path} 下按类型分子目录:
 * <pre>
 *   data/media/
 *     images/  20261115-090528-64fb0.jpg
 *     audio/   20261115-115605-17b978.mp3
 *     video/   20261115-125358-5c11f4.mp4
 * </pre>
 */
@Component
public class GeneratedMediaStore {

    private static final Logger log = LoggerFactory.getLogger(GeneratedMediaStore.class);

    private static final DateTimeFormatter FILE_TS = DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss");

    /** 允许的文件名字符 —— 用来挡路径穿越(../../etc/passwd 之类) */
    private static final String SAFE_NAME = "^[A-Za-z0-9._-]+$";

    /**
     * 产物的类型 —— 决定子目录、默认扩展名和日志前缀。
     */
    public enum Kind {
        /** 图片(文生图、多模态的图) */
        IMAGE("images", "jpg", "[image]"),
        /** 音频(TTS) */
        AUDIO("audio", "mp3", "[audio]"),
        /** 视频(图生视频) */
        VIDEO("video", "mp4", "[video]");

        private final String dir;
        private final String defaultExtension;
        private final String logTag;

        Kind(String dir, String defaultExtension, String logTag) {
            this.dir = dir;
            this.defaultExtension = defaultExtension;
            this.logTag = logTag;
        }

        /** 子目录名 */
        public String dir() {
            return dir;
        }

        /** 默认扩展名(不含点) */
        public String defaultExtension() {
            return defaultExtension;
        }

        /** 日志前缀 */
        public String logTag() {
            return logTag;
        }
    }

    /** 根目录 */
    private final Path root;

    /** 下载厂商产物的客户端(带超时,免得厂商 OSS 卡住时把线程挂死) */
    private final RestClient downloadClient;

    public GeneratedMediaStore(@Value("${app.media.storage-path:./data/media}") String storagePath) {
        this.root = Paths.get(storagePath).toAbsolutePath().normalize();
        HttpClient httpClient = HttpClient.newBuilder()
                .connectTimeout(Duration.ofSeconds(10))
                .followRedirects(HttpClient.Redirect.NORMAL)
                .build();
        JdkClientHttpRequestFactory factory = new JdkClientHttpRequestFactory(httpClient);
        factory.setReadTimeout(Duration.ofSeconds(120));
        this.downloadClient = RestClient.builder().requestFactory(factory).build();
    }

    /**
     * 存一份产物。
     *
     * @param kind      产物类型
     * @param bytes     内容
     * @param extension 扩展名(不含点);null / 空 = 用该类型的默认扩展名
     * @return 文件名(不含目录)
     */
    public String save(Kind kind, byte[] bytes, String extension) {
        String ext = normalizeExtension(extension, kind.defaultExtension());
        // 文件名里加一段随机数:同一毫秒内并发保存也不会撞名
        String name = FILE_TS.format(LocalDateTime.now()) + "-"
                + Long.toHexString(System.nanoTime() & 0xFFFFFFL)
                + "-" + Integer.toHexString((int) (java.util.UUID.randomUUID().getLeastSignificantBits() & 0xFFFF))
                + "." + ext;
        Path dir = dirOf(kind);
        try {
            Files.createDirectories(dir);
            Files.write(dir.resolve(name), bytes);
        }
        catch (IOException e) {
            throw new UncheckedIOException("写" + kind.logTag() + "产物失败:" + name, e);
        }
        log.info("{} 产物已保存:{}/{} ({} 字节)", kind.logTag(), dir, name, bytes.length);
        return name;
    }

    /**
     * 存一份产物(用该类型的默认扩展名)。
     *
     * @param kind  产物类型
     * @param bytes 内容
     * @return 文件名(不含目录)
     */
    public String save(Kind kind, byte[] bytes) {
        return save(kind, bytes, null);
    }

    /**
     * 下载厂商给的产物并落盘。
     *
     * <p>⚠️ <b>必须用 {@code URI.create(url)} 而不是把 url 当字符串模板传</b>:
     * OSS 的签名是对「原始 query 串」算的,而 URL 模板展开会把签名里的
     * {@code +} 转义成 {@code %2B}(或者反过来),签名对不上 → 403
     * {@code SignatureDoesNotMatch}。实测踩过。
     *
     * @param kind      产物类型
     * @param url       厂商返回的下载地址(带签名,24 小时有效)
     * @param extension 扩展名(null = 默认)
     * @return 落盘后的文件名;下载失败返回 null(厂商链接仍然有效,别让整个生成失败)
     */
    public String downloadAndSave(Kind kind, String url, String extension) {
        if (url == null || url.isBlank()) {
            return null;
        }
        byte[] bytes;
        try {
            bytes = downloadClient.get()
                    .uri(URI.create(url))
                    .retrieve()
                    .body(byte[].class);
        }
        catch (RuntimeException e) {
            log.warn("{} 下载产物失败(厂商链接仍然有效): {}", kind.logTag(), e.getMessage());
            return null;
        }
        if (bytes == null || bytes.length == 0) {
            log.warn("{} 下载产物失败:响应体为空", kind.logTag());
            return null;
        }
        // 图片的扩展名按文件头 magic 判断(厂商可能返回 PNG/WebP,写死 jpg 会导致坏图)
        String ext = extension;
        if (kind == Kind.IMAGE && (ext == null || ext.isBlank())) {
            ext = detectImageExtension(bytes);
        }
        return save(kind, bytes, ext);
    }

    /**
     * 读回一份产物。
     *
     * @param kind 产物类型
     * @param name 文件名(不含目录)
     * @return 文件内容;不存在 / 文件名不合法返回 null
     */
    public Resource load(Kind kind, String name) {
        if (name == null || !name.matches(SAFE_NAME)) {
            // 文件名不合法 —— 挡掉路径穿越
            return null;
        }
        Path dir = dirOf(kind);
        Path path = dir.resolve(name).normalize();
        if (!path.startsWith(dir) || !Files.isRegularFile(path)) {
            return null;
        }
        try {
            return new ByteArrayResource(Files.readAllBytes(path));
        }
        catch (IOException e) {
            log.warn("{} 读取产物失败:{} {}", kind.logTag(), name, e.getMessage());
            return null;
        }
    }

    /** 该类型的存储目录 */
    public Path dirOf(Kind kind) {
        return root.resolve(kind.dir());
    }

    /** 根目录(给日志/接口展示用) */
    public String storageDir() {
        return root.toString();
    }

    /**
     * 猜图片的真实扩展名 —— 看文件头 magic,不靠调用方传字符串。
     *
     * <p>为什么需要:之前调用方一律硬编码 "jpg",厂商真返回 PNG 时,
     * 落盘文件后缀还是 {@code .jpg},读取时按后缀给 {@code Content-Type: image/jpeg}
     * → 浏览器拿 JPEG 解 PNG → **坏图**。
     *
     * @param bytes 图片内容
     * @return 扩展名(不含点);认不出来返回 null(调用方决定用默认扩展名)
     */
    public static String detectImageExtension(byte[] bytes) {
        if (bytes == null || bytes.length < 12) {
            return null;
        }
        if ((bytes[0] & 0xFF) == 0x89 && bytes[1] == 'P' && bytes[2] == 'N' && bytes[3] == 'G') {
            return "png";
        }
        if ((bytes[0] & 0xFF) == 0xFF && (bytes[1] & 0xFF) == 0xD8 && (bytes[2] & 0xFF) == 0xFF) {
            return "jpg";
        }
        if (bytes[0] == 'G' && bytes[1] == 'I' && bytes[2] == 'F') {
            return "gif";
        }
        // RIFF....WEBP
        if (bytes[0] == 'R' && bytes[1] == 'I' && bytes[2] == 'F' && bytes[3] == 'F'
                && bytes[8] == 'W' && bytes[9] == 'E' && bytes[10] == 'B' && bytes[11] == 'P') {
            return "webp";
        }
        return null;
    }

    /** 扩展名清洗:去掉路径分隔符和点,空则用默认值 */
    private static String normalizeExtension(String extension, String fallback) {
        if (extension == null || extension.isBlank()) {
            return fallback;
        }
        String ext = extension.toLowerCase(java.util.Locale.ROOT).replaceAll("[^a-z0-9]", "");
        return ext.isEmpty() ? fallback : ext;
    }
}
