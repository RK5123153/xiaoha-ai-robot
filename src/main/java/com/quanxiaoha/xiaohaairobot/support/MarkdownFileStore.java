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
import java.time.YearMonth;
import java.util.HexFormat;
import java.util.List;
import java.util.UUID;

/**
 * 知识库问答文件的落盘仓库 —— 上传的问答文件存在这儿
 * (现在支持 Markdown / PDF / Word / TXT,见 {@link KnowledgeFileType})。
 *
 * <p>和 {@link GeneratedMediaStore}(存文生图/音频/视频的产物)是一对:那边存的是厂商生成的产物,
 * 这边存的是运营上传的源文件。
 *
 * <p>⚠️ <b>类名还叫「Markdown」是有原因的</b>:它存的是
 * {@code t_ai_customer_service_md_storage} 这张表对应的文件,表名、配置项
 * ({@code app.customer-service.md-storage-path})都是「md」时代定的 —— 改名要连着
 * 表和配置一起改,不值当。类名留着,职责已经泛化了。
 *
 * <p>⚠️ <b>落盘的文件名是服务端生成的 UUID,不含用户输入的任何字符</b>:
 * 原始文件名是用户可控的(可能带 {@code ../} 或路径分隔符),把它拼进落盘路径就是路径穿越漏洞。
 * 原始名字只作展示,记在 {@code t_ai_customer_service_md_storage.original_file_name} 列里。
 *
 * <p>⚠️ <b>库里存的是相对路径</b>(相对 {@code app.customer-service.md-storage-path}),
 * 换机器/换部署目录时只要改配置,库里那些记录不用动。绝对路径写死在库里,换台机器就全找不到了。
 */
@Component
public class MarkdownFileStore {

    private static final Logger log = LoggerFactory.getLogger(MarkdownFileStore.class);

    /** 读文件时的缓冲区 */
    private static final int BUFFER_SIZE = 8192;

    /**
     * 「控制字符」占比超过这个数,就判定不是文本。
     *
     * <p>取值 2%:<b>正常的 Markdown 里控制字符几乎为零</b>(除了 {@code \n \r \t}),
     * 所以这个阈值留足了余量、不会误伤正常文件;而二进制文件(图片、压缩包、可执行文件)
     * 里控制字符随便就有 10% 以上。
     *
     * <p>⚠️ <b>别把阈值调到 10%</b>:一个 64 字节的随机文件,控制字符占比低于 10% 的概率有 40% ——
     * 实测就有个随机文件因此被当成了文本放进去。
     */
    private static final double MAX_CONTROL_CHAR_RATIO = 0.02D;

    /** 存储根目录(绝对路径、已 normalize) */
    private final Path root;

    public MarkdownFileStore(CustomerServiceProperties properties) {
        this.root = Paths.get(properties.getMdStoragePath()).toAbsolutePath().normalize();
    }

    /**
     * 落盘结果。
     *
     * @param newFileName  磁盘上的文件名(UUID + 扩展名)
     * @param relativePath 相对存储根目录的路径(库里 {@code file_path} 存的就是它)
     * @param size         文件字节数
     * @param sha256       内容 SHA-256(十六进制小写)
     * @param md5          内容 MD5(十六进制小写)—— 秒传/断点续传要用
     * @param textLike     内容是不是像文本(false = 整个文件里有 NUL 字节,或控制字符占比超阈值 → 多半是二进制)
     * @param head         文件头若干字节 —— 用来核对「内容和扩展名对不对得上」
     *                     (见 {@link KnowledgeFileType#contentMatches(byte[])})
     */
    public record StoredFile(String newFileName, String relativePath, long size, String sha256,
                              String md5, boolean textLike, byte[] head) {
    }

    /**
     * 把上传的文件存下来 —— <b>一次读盘</b>同时干三件事:算 SHA-256、判断是不是文本、写文件。
     *
     * <p>⚠️ <b>为什么不先 {@code getBytes()} 再处理</b>:一个 10MB 的文件读进内存就是 10MB 的堆占用,
     * 而且要读两遍(一遍算 hash、一遍落盘)。这里边读边算边写,内存占用就是一个 8KB 的缓冲区。
     *
     * @param file      上传的文件
     * @param extension 落盘时的扩展名(不含点)—— 按文件的真实格式给,别一律 .md
     * @return 落盘结果
     * @throws IOException 读文件或写磁盘失败
     */
    public StoredFile store(MultipartFile file, String extension) throws IOException {
        String newFileName = UUID.randomUUID() + "." + extension;
        // 按「年/月」分目录:知识库会攒下成百上千个文件,全堆在一个目录里
        // 在 Windows 上列目录会明显变慢;分月之后每个目录的文件数是可控的。
        String relativePath = monthDir() + "/" + newFileName;
        Path target = resolve(relativePath);
        Files.createDirectories(target.getParent());

        Digesting digesting = new Digesting();
        byte[] buffer = new byte[BUFFER_SIZE];
        try (InputStream in = file.getInputStream();
             OutputStream out = Files.newOutputStream(target,
                     StandardOpenOption.CREATE, StandardOpenOption.TRUNCATE_EXISTING)) {
            int read;
            while ((read = in.read(buffer)) > 0) {
                digesting.update(buffer, read);
                out.write(buffer, 0, read);
            }
        }
        return finish(digesting, newFileName, relativePath);
    }

    /**
     * 把若干分片拼成一个完整文件落盘 —— 大文件分片上传的最后一步。
     *
     * <p>⚠️ <b>分片必须按顺序拼</b>(调用方负责排序):顺序错了,拼出来的是一份「每一段都对、
     * 但整体是乱的」文件 —— 大小可能刚好对得上,MD5 却不匹配。
     * 合并完的 MD5 会和前端一开始给的值对一下(见合并接口),对不上就说明传错了片。
     *
     * <p>⚠️ <b>同样是边读边算边写</b>:一个 100MB 的文件不会整个进内存,
     * 内存占用就是一个 8KB 的缓冲区。
     *
     * @param chunkFiles 分片文件(按顺序)
     * @param extension  落盘时的扩展名(不含点)
     * @return 落盘结果(SHA-256 / MD5 都是拼接后那个完整文件的)
     * @throws IOException 读分片或写磁盘失败
     */
    public StoredFile storeChunks(List<Path> chunkFiles, String extension) throws IOException {
        String newFileName = UUID.randomUUID() + "." + extension;
        String relativePath = monthDir() + "/" + newFileName;
        Path target = resolve(relativePath);
        Files.createDirectories(target.getParent());

        Digesting digesting = new Digesting();
        byte[] buffer = new byte[BUFFER_SIZE];
        try (OutputStream out = Files.newOutputStream(target,
                StandardOpenOption.CREATE, StandardOpenOption.TRUNCATE_EXISTING)) {
            for (Path chunk : chunkFiles) {
                try (InputStream in = Files.newInputStream(chunk)) {
                    int read;
                    while ((read = in.read(buffer)) > 0) {
                        digesting.update(buffer, read);
                        out.write(buffer, 0, read);
                    }
                }
            }
        }
        return finish(digesting, newFileName, relativePath);
    }

    /** 收尾:算摘要、判文本、记日志 */
    private StoredFile finish(Digesting digesting, String newFileName, String relativePath) {
        String sha256 = HexFormat.of().formatHex(digesting.sha256.digest());
        String md5 = HexFormat.of().formatHex(digesting.md5.digest());
        boolean textLike = isTextLike(digesting.hasNul, digesting.controlCount, digesting.total);
        log.info("[md-store] 文件已落盘:{} ({} 字节, sha256={}, md5={}, 文本={})",
                relativePath, digesting.total, sha256, md5, textLike);
        return new StoredFile(newFileName, relativePath, digesting.total, sha256, md5, textLike,
                digesting.head());
    }

    /**
     * 边读边算摘要 + 统计文本特征 —— 两个落盘入口共用。
     *
     * <p>⚠️ <b>文本特征统计必须按【无符号】比较</b>(byte 是有符号的):
     * 中文 UTF-8 的字节都 &gt;= 0x80,按有符号比较是负数,会被当成控制字符 ——
     * 整个中文 Markdown 都会被误判成二进制。
     */
    private static final class Digesting {

        /**
         * 文件头留多少字节 —— 用来核对「内容和扩展名对不对得上」。
         *
         * <p>⚠️ 1KB 而不是几十字节:PDF 的头是 {@code "%PDF-"},但有些生成器
         * 会在前面塞一点垃圾,要求它必须在第 0 位会误伤。
         */
        private static final int HEAD_SIZE = 1024;

        private final MessageDigest sha256 = sha256Digest();

        /**
         * ⚠️ 顺手把 MD5 也算出来:字节本来就要过一遍,多算一个摘要不花额外的 IO
         * (再读一遍文件才算得出来 —— 那才是真浪费)。前端上传前算的也是 MD5,
         * 两边对得上,这个文件以后就能享受秒传。
         */
        private final MessageDigest md5 = md5Digest();

        /** 总字节数 */
        private long total;
        /** 控制字符个数 */
        private long controlCount;
        /** 有没有 NUL 字节 */
        private boolean hasNul;
        /** 文件头(最多 {@link #HEAD_SIZE} 字节) */
        private final byte[] head = new byte[HEAD_SIZE];
        /** 文件头已经攒了多少字节 */
        private int headLength;

        /** 把读到的这一段吃进去:算摘要 + 统计文本特征 */
        void update(byte[] buffer, int length) {
            for (int i = 0; i < length; i++) {
                int v = buffer[i] & 0xFF;
                if (v == 0) {
                    hasNul = true;
                } else if ((v < 0x20 && v != '\n' && v != '\r' && v != '\t') || v == 0x7F) {
                    controlCount++;
                }
            }
            // ⚠️ 文件头顺手留一份:字节本来就要过一遍,多留 1KB 不花额外的 IO
            if (headLength < HEAD_SIZE) {
                int n = Math.min(length, HEAD_SIZE - headLength);
                System.arraycopy(buffer, 0, head, headLength, n);
                headLength += n;
            }
            sha256.update(buffer, 0, length);
            md5.update(buffer, 0, length);
            total += length;
        }

        /** 文件头(只返回真正读到的那些字节) */
        byte[] head() {
            return java.util.Arrays.copyOf(head, headLength);
        }
    }

    /**
     * 删掉一个已落盘的文件 —— 入库失败时用来回滚(不然磁盘上留个没记录的文件,谁也管不着)。
     *
     * @param relativePath 相对路径
     * @return 删掉了返回 true;文件本来就不在也算成功
     */
    public boolean delete(String relativePath) {
        try {
            Path path = resolve(relativePath);
            boolean deleted = Files.deleteIfExists(path);
            if (deleted) {
                log.info("[md-store] 文件已删除:{}", relativePath);
            }
            return true;
        } catch (IOException | RuntimeException e) {
            // ⚠️ 删不掉不能把主流程搞挂:文件已经落盘了,回滚只是尽力而为
            log.warn("[md-store] 删除文件失败:{} ({})", relativePath, e.getMessage());
            return false;
        }
    }

    /**
     * 相对路径 → 绝对路径。
     *
     * @param relativePath 相对存储根目录的路径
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

    /** 存储根目录(给日志/接口展示用) */
    public String storageDir() {
        return root.toString();
    }

    /** 当月的子目录,形如 {@code 2025/11} */
    private static String monthDir() {
        YearMonth ym = YearMonth.now();
        return String.format("%d/%02d", ym.getYear(), ym.getMonthValue());
    }

    /**
     * 判断内容是不是文本。
     *
     * <p>⚠️ <b>判据是「整个文件」,不是文件头</b> —— 只看头几 KB 是漏得掉的:
     * 一个 64 字节的随机文件,前 4096 字节里<b>一个 NUL 都没有</b>的概率有 77%
     * (每个字节是 NUL 的概率 1/256,64 个字节全躲开的概率 (255/256)^64)。
     * 实测就是这么漏进去一个二进制文件。
     *
     * <p>两条判据:
     * <ol>
     *   <li><b>整个文件里有 NUL 字节</b> → 一定是二进制(文本文件里不该有 NUL);</li>
     *   <li><b>控制字符占比超过 2%</b> → 多半是二进制(图片、压缩包、可执行文件里到处都是控制字符)。</li>
     * </ol>
     * 正常的中文 Markdown 里没有 NUL,控制字符也只有换行/制表符那几种,两条都过。
     *
     * <p>⚠️ <b>判不出来的极端情况:一个几十字节的随机文件</b> —— 它可能既没有 NUL、
     * 控制字符又刚好少于 2%,于是被当成文本放进去。
     * 真实的二进制文件(图片、压缩包、可执行文件)动辄几百 KB,控制字符占比远超阈值,稳稳被拦。
     * 放过一个几十字节的随机文件顶多是让向量化产出几段垃圾 chunk,不是安全问题。
     *
     * @param hasNul       整个文件里有没有 NUL 字节
     * @param controlCount 控制字符的个数
     * @param total        文件总字节数
     * @return true = 像文本
     */
    private static boolean isTextLike(boolean hasNul, long controlCount, long total) {
        if (hasNul) {
            return false;
        }
        if (total <= 0) {
            // 空文件:交给上层按「空文件」拒掉,这里不当成二进制
            return true;
        }
        return (double) controlCount / (double) total <= MAX_CONTROL_CHAR_RATIO;
    }

    private static MessageDigest sha256Digest() {
        try {
            return MessageDigest.getInstance("SHA-256");
        } catch (NoSuchAlgorithmException e) {
            // SHA-256 是 JDK 必须支持的算法,走不到这儿
            throw new IllegalStateException("当前 JDK 不支持 SHA-256", e);
        }
    }

    /** MD5 摘要 —— 秒传/断点续传要用(和前端算的是同一个算法,同一个字节序列) */
    private static MessageDigest md5Digest() {
        try {
            return MessageDigest.getInstance("MD5");
        } catch (NoSuchAlgorithmException e) {
            // MD5 是 JDK 必须支持的算法,走不到这儿
            throw new IllegalStateException("当前 JDK 不支持 MD5", e);
        }
    }
}
