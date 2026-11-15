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
import java.util.Locale;

/**
 * 生成图的落盘仓库 —— 解决「厂商给的图片链接只有 24 小时有效期」这个问题。
 *
 * <p><b>为什么需要它</b>:文生图接口返回的是厂商 OSS 上的<b>签名链接</b>
 * (形如 {@code ...?Expires=1794790185&Signature=...}),实测有效期只有 <b>24 小时</b>。
 * 直接把这个链接返回给前端,当天的图第二天就变成 404 —— 用户的聊天记录里全是裂图。
 * 所以这里在生成后立刻把图下载下来存到本地,对外只暴露我们自己的链接。
 *
 * <p><b>存哪儿</b>:{@code app.image-generation.storage-path}(默认 {@code ./data/generated-images}),
 * 和其它本地数据(聊天记忆、反馈)放在一起。
 *
 * <p><b>文件名</b>:{@code yyyyMMdd-HHmmss-随机串.jpg},带时间戳方便按时间清理。
 */
@Component
public class GeneratedImageStore {

    private static final Logger log = LoggerFactory.getLogger(GeneratedImageStore.class);

    private static final DateTimeFormatter FILE_TS = DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss");

    /** 允许的文件名字符 —— 用来挡路径穿越(../../etc/passwd 之类) */
    private static final String SAFE_NAME = "^[A-Za-z0-9._-]+$";

    private final Path storageDir;

    private final RestClient downloadClient;

    public GeneratedImageStore(
            @Value("${app.image-generation.storage-path:./data/generated-images}") String storagePath) {
        this.storageDir = Paths.get(storagePath).toAbsolutePath().normalize();
        try {
            Files.createDirectories(this.storageDir);
        }
        catch (IOException e) {
            throw new UncheckedIOException("创建生成图目录失败:" + this.storageDir, e);
        }
        // 下载用 JDK 的 HttpClient:带连接/读取超时,免得厂商 OSS 卡住时把请求线程挂死
        HttpClient httpClient = HttpClient.newBuilder()
                .connectTimeout(Duration.ofSeconds(10))
                .followRedirects(HttpClient.Redirect.NORMAL)
                .build();
        JdkClientHttpRequestFactory factory = new JdkClientHttpRequestFactory(httpClient);
        factory.setReadTimeout(Duration.ofSeconds(60));
        this.downloadClient = RestClient.builder().requestFactory(factory).build();
    }

    /**
     * 下载厂商给的图片并落盘。
     *
     * @param providerUrl 厂商返回的图片 URL
     * @param extension   文件扩展名(不含点,比如 {@code jpg})
     * @return 落盘后的文件名(不含目录);失败返回 null
     */
    public String downloadAndSave(String providerUrl, String extension) {
        if (providerUrl == null || providerUrl.isBlank()) {
            return null;
        }
        byte[] bytes;
        try {
            bytes = downloadClient.get()
                    .uri(URI.create(providerUrl))
                    .retrieve()
                    .body(byte[].class);
        }
        catch (RuntimeException e) {
            // 下载失败不该让整个「生成」失败 —— 厂商链接还在,只是我们没存下来
            log.warn("[image] 下载生成图失败(厂商链接仍然有效): {}", e.getMessage());
            return null;
        }
        if (bytes == null || bytes.length == 0) {
            log.warn("[image] 下载生成图失败:响应体为空");
            return null;
        }
        return save(bytes, extension);
    }

    /**
     * 把字节写成文件。
     *
     * @param bytes     图片内容
     * @param extension 扩展名(不含点)
     * @return 文件名(不含目录)
     */
    public String save(byte[] bytes, String extension) {
        String ext = (extension == null || extension.isBlank()) ? "jpg"
                : extension.toLowerCase(Locale.ROOT).replaceAll("[^a-z0-9]", "");
        String name = FILE_TS.format(LocalDateTime.now()) + "-"
                + Long.toHexString(System.nanoTime() & 0xFFFFFFL) + "." + ext;
        try {
            Files.write(storageDir.resolve(name), bytes);
        }
        catch (IOException e) {
            throw new UncheckedIOException("写生成图失败:" + name, e);
        }
        log.info("[image] 生成图已保存:{}/{}", storageDir, name);
        return name;
    }

    /**
     * 读回一张本地生成图。
     *
     * @param name 文件名(不含目录)
     * @return 文件内容;不存在返回 null
     */
    public Resource load(String name) {
        if (name == null || !name.matches(SAFE_NAME)) {
            // 文件名不合法 —— 挡掉路径穿越
            return null;
        }
        Path path = storageDir.resolve(name).normalize();
        if (!path.startsWith(storageDir) || !Files.isRegularFile(path)) {
            return null;
        }
        try {
            return new ByteArrayResource(Files.readAllBytes(path));
        }
        catch (IOException e) {
            log.warn("[image] 读取生成图失败:{} {}", name, e.getMessage());
            return null;
        }
    }

    /** 本地存储目录(给日志/接口展示用) */
    public String storageDir() {
        return storageDir.toString();
    }
}
