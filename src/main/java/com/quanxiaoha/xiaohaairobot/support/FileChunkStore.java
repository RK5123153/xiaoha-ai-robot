package com.quanxiaoha.xiaohaairobot.support;

import com.quanxiaoha.xiaohaairobot.config.CustomerServiceProperties;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;
import org.springframework.web.multipart.MultipartFile;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.StandardOpenOption;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.List;

/**
 * 分片文件的落盘仓库 —— 大文件上传时切出来的那些片存在这儿。
 *
 * <p>和 {@link MarkdownFileStore}(存完整的 .md 文件)是一对:那边存「合并好的知识文件」,
 * 这边存「还没拼起来的碎片」。合并成功后,碎片由 {@link #deleteSession} 清掉。
 *
 * <p>⚠️ <b>分片的目录名是服务端生成的 upload_id(UUID),不含用户输入的任何字符</b>:
 * 原始文件名、文件 MD5 都是用户可控的,把它们拼进落盘路径就是路径穿越漏洞。
 * 文件名由服务端另存一列(见 {@code t_file_chunk_info.chunk_path})。
 *
 * <p>⚠️ <b>库里存的是相对路径</b>(相对 {@code app.customer-service.chunk-storage-path}),
 * 换机器/换部署目录时只要改配置。
 */
@Component
public class FileChunkStore {

    private static final Logger log = LoggerFactory.getLogger(FileChunkStore.class);

    /** 读文件时的缓冲区 */
    private static final int BUFFER_SIZE = 8192;

    /** 存储根目录(绝对路径、已 normalize) */
    private final Path root;

    public FileChunkStore(CustomerServiceProperties properties) {
        this.root = Paths.get(properties.getChunkStoragePath()).toAbsolutePath().normalize();
    }

    /**
     * 分片落盘结果。
     *
     * @param relativePath 相对存储根目录的路径(库里 {@code chunk_path} 存的就是它)
     * @param size         分片字节数
     * @param md5          分片自身的 MD5(十六进制小写)—— 用来核对这一片有没有传坏
     */
    public record StoredChunk(String relativePath, long size, String md5) {
    }

    /**
     * 把一片落盘。
     *
     * <p>⚠️ <b>同名覆盖</b>:同一片重传(断点续传时前端可能重传某一片)直接覆盖旧的 ——
     * 「续传」本来就允许重传,旧的那片是残缺的,留着反而会拼出坏文件。
     *
     * @param uploadId    上传会话 ID(服务端生成的 UUID)
     * @param chunkNumber 分片序号(从 0 开始)
     * @param file        分片内容
     * @return 落盘结果
     * @throws IOException 写盘失败
     */
    public StoredChunk store(String uploadId, int chunkNumber, MultipartFile file) throws IOException {
        String relativePath = uploadId + "/" + chunkNumber + ".part";
        Path target = resolve(relativePath);
        Files.createDirectories(target.getParent());

        MessageDigest digest = md5Digest();
        byte[] buffer = new byte[BUFFER_SIZE];
        long total = 0;
        try (InputStream in = file.getInputStream();
             OutputStream out = Files.newOutputStream(target,
                     StandardOpenOption.CREATE, StandardOpenOption.TRUNCATE_EXISTING)) {
            int read;
            while ((read = in.read(buffer)) > 0) {
                digest.update(buffer, 0, read);
                out.write(buffer, 0, read);
                total += read;
            }
        }
        String md5 = HexFormat.of().formatHex(digest.digest());
        log.info("[chunk-store] 分片已落盘:{} ({} 字节, md5={})", relativePath, total, md5);
        return new StoredChunk(relativePath, total, md5);
    }

    /**
     * 相对路径 → 绝对路径。
     *
     * @param relativePath 相对路径
     * @return 绝对路径
     */
    public Path resolve(String relativePath) {
        Path path = root.resolve(relativePath).normalize();
        // ⚠️ normalize 之后必须再确认没跳出根目录 —— 挡掉 ../ 之类的路径穿越
        if (!path.startsWith(root)) {
            throw new IllegalArgumentException("非法路径(跳出存储根目录):" + relativePath);
        }
        return path;
    }

    /**
     * 删掉一片 —— 入库失败时用来回滚(不然磁盘上留个没记录的分片,谁也管不着)。
     *
     * @param relativePath 相对路径
     * @return 删掉了返回 true;文件本来就不在也算成功
     */
    public boolean delete(String relativePath) {
        try {
            boolean deleted = Files.deleteIfExists(resolve(relativePath));
            if (deleted) {
                log.info("[chunk-store] 分片已删除:{}", relativePath);
            }
            return true;
        } catch (IOException | RuntimeException e) {
            // ⚠️ 删不掉不能把主流程搞挂:记录已经处理完了,分片只是占地方,记一条 WARN 就行
            log.warn("[chunk-store] 删除分片失败:{} ({})", relativePath, e.getMessage());
            return false;
        }
    }

    /**
     * 列出根目录下的<b>会话目录名</b>(每个目录名就是一个 upload_id)。
     *
     * <p>⚠️ <b>只列目录,不列文件</b>:根目录下的目录一律是「某个会话的分片目录」——
     * 目录名是服务端生成的 UUID,不含用户输入,不会和别的目录重名。
     *
     * @return 会话 ID 列表(根目录不存在就是空列表)
     */
    public List<String> listSessionIds() {
        if (!Files.isDirectory(root)) {
            return List.of();
        }
        try (var stream = Files.list(root)) {
            return stream.filter(Files::isDirectory)
                    .map(path -> path.getFileName().toString())
                    .toList();
        } catch (IOException e) {
            log.warn("[chunk-store] 列会话目录失败:{} ({})", root, e.getMessage());
            return List.of();
        }
    }

    /**
     * 目录的最后修改时间 —— 用来判断「这个目录最近还在动吗」。
     *
     * <p>⚠️ <b>目录的 mtime 会随着里面的文件增删而更新</b>:每传进一片,
     * 目录的 mtime 就是那一刻。所以「mtime 很旧」= 「这个目录没人碰了」。
     *
     * @param uploadId 上传会话 ID
     * @return 最后修改时间(毫秒);目录不存在返回 -1
     */
    public long lastModified(String uploadId) {
        try {
            Path dir = resolve(uploadId);
            if (!Files.isDirectory(dir)) {
                return -1L;
            }
            return Files.getLastModifiedTime(dir).toMillis();
        } catch (IOException | RuntimeException e) {
            log.warn("[chunk-store] 读目录修改时间失败:{} ({})", uploadId, e.getMessage());
            return -1L;
        }
    }

    /**
     * 删掉整个会话的分片目录 —— 合并成功后清理。
     *
     * <p>⚠️ <b>删不干净也不能抛异常</b>:目录里可能有正在被别的东西读着的文件
     * (Windows 上删不掉正在打开的文件),这时候残留几个碎片只是占地方。
     *
     * @param uploadId 上传会话 ID
     */
    public void deleteSession(String uploadId) {
        try {
            Path dir = resolve(uploadId);
            if (!Files.isDirectory(dir)) {
                return;
            }
            try (var stream = Files.walk(dir)) {
                stream.filter(Files::isRegularFile).forEach(path -> {
                    try {
                        Files.deleteIfExists(path);
                    } catch (IOException e) {
                        log.warn("[chunk-store] 删除分片文件失败:{} ({})", path, e.getMessage());
                    }
                });
            }
            Files.deleteIfExists(dir);
            log.info("[chunk-store] 会话分片目录已清理:{}", uploadId);
        } catch (IOException | RuntimeException e) {
            log.warn("[chunk-store] 清理会话分片目录失败:{} ({})", uploadId, e.getMessage());
        }
    }

    /** 存储根目录(给日志用) */
    public String storageDir() {
        return root.toString();
    }

    private static MessageDigest md5Digest() {
        try {
            return MessageDigest.getInstance("MD5");
        } catch (NoSuchAlgorithmException e) {
            // MD5 是 JDK 必须支持的算法,走不到这儿
            throw new IllegalStateException("当前 JDK 不支持 MD5", e);
        }
    }
}
