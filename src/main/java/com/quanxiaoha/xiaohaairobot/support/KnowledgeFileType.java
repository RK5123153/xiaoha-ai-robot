package com.quanxiaoha.xiaohaairobot.support;

import java.nio.charset.StandardCharsets;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;

/**
 * 知识库支持的文件格式 —— <b>白名单只在一个地方定义</b>。
 *
 * <p>上传入口(格式校验)、落盘(文件后缀)、读取(选哪个 Reader)三处都以这里为准:
 * 加一种格式只改这个枚举,别的地方自动跟着对。
 *
 * <p>⚠️ <b>不同格式的「初始读取粒度」不一样</b>:
 * <ul>
 *   <li>{@link #MARKDOWN} —— 解析成小节(带标题层级),能带出面包屑;</li>
 *   <li>{@link #PDF} —— <b>按页</b>读(一页一个文档块),页内再按 token 切;</li>
 *   <li>{@link #WORD} / {@link #TXT} —— <b>整篇</b>读(一个文档块),超长了再按 token 切。</li>
 * </ul>
 *
 * <p>⚠️ <b>「是不是文本」和「用哪个 Reader」是两回事</b>:
 * PDF / Word 本身就是二进制(正常的),拿「内容必须是文本」去卡它们会把好文件全拒掉;
 * 但 Markdown / txt 就必须是文本 —— 把二进制改个后缀传上来,解析出来的是一堆乱码。
 */
public enum KnowledgeFileType {

    /** Markdown(.md / .markdown)—— 底层 commonmark,能解析出标题层级 */
    MARKDOWN("md", "markdown"),

    /** PDF(.pdf)—— 底层 Apache PDFBox,按页读 */
    PDF("pdf"),

    /** Word(.doc / .docx)—— 底层 Apache Tika,整篇读 */
    WORD("doc", "docx"),

    /** 纯文本(.txt)—— 整篇读 */
    TXT("txt");

    /**
     * 这个格式认的扩展名(小写、不含点)。
     *
     * <p>⚠️ <b>用 List 不用 Set</b>:Set 的迭代顺序是不确定的,
     * 「主扩展名」(落盘时用的那个)就无从谈起了 —— {@code Set.of("md", "markdown")}
     * 的第一个元素可能是 "markdown"。
     */
    private final List<String> extensions;

    KnowledgeFileType(String... extensions) {
        this.extensions = List.of(extensions);
    }

    /**
     * 这个格式认的扩展名。
     *
     * @return 扩展名集合(小写、不含点)
     */
    public Set<String> extensions() {
        return Set.copyOf(extensions);
    }

    /**
     * 落盘时用的扩展名(取第一个)。
     *
     * <p>⚠️ 落盘的文件名是服务端生成的 UUID + 这个后缀(<b>不含用户输入的任何字符</b>),
     * 原始文件名只作展示,记在 {@code original_file_name} 列里。
     *
     * @return 扩展名(不含点)
     */
    public String primaryExtension() {
        return extensions.get(0);
    }

    /**
     * 是不是纯文本格式 —— <b>只有文本格式才需要「内容必须是文本」那道检查</b>。
     *
     * @return true = 纯文本(md / txt)
     */
    public boolean isTextBased() {
        return this == MARKDOWN || this == TXT;
    }

    /**
     * 文件名 → 格式。
     *
     * <p>⚠️ <b>只看扩展名</b>:不看 Content-Type —— 浏览器对同一个后缀给的 MIME 类型
     * 五花八门({@code .md} 见过 {@code text/markdown}、{@code text/plain}、
     * {@code application/octet-stream}),拿它当判据会把正常的上传拦下来。
     * 内容对不对得上,交给 {@link #contentMatches(byte[])} 按文件的真实字节判断。
     *
     * @param fileName 原始文件名(可以带路径)
     * @return 对应的格式;<b>不支持返回 null</b>(调用方据此拒绝)
     */
    public static KnowledgeFileType of(String fileName) {
        if (fileName == null) {
            return null;
        }
        int dot = fileName.lastIndexOf('.');
        // ⚠️ 没有点、或者点后面是空的(「faq.」)→ 没有扩展名
        if (dot < 0 || dot == fileName.length() - 1) {
            return null;
        }
        // ⚠️ 统一转小写:「产品FAQ.PDF」和「产品FAQ.pdf」是同一个格式
        String extension = fileName.substring(dot + 1).toLowerCase(Locale.ROOT);
        for (KnowledgeFileType type : values()) {
            if (type.extensions.contains(extension)) {
                return type;
            }
        }
        return null;
    }

    /**
     * 知识库支持的全部扩展名(小写、不含点)—— 给错误提示用。
     *
     * @return 扩展名集合
     */
    public static Set<String> supportedExtensions() {
        Set<String> all = new LinkedHashSet<>();
        for (KnowledgeFileType type : values()) {
            all.addAll(type.extensions);
        }
        return all;
    }

    /**
     * 文件头这几个字节,像不像这个格式。
     *
     * <p>⚠️ <b>为什么上传时就要查一道</b>:扩展名是用户可控的 —— 把 {@code .docx}
     * 改名成 {@code .pdf} 传上来,后端按 {@code .pdf} 走 PDFBox,解析时炸在
     * 「文件已入库、状态是失败、错误信息是一串 PDFBox 的堆栈」上。
     * 在上传入口就按真实字节头拦下来,用户拿到的是一句「文件和扩展名对不上」。
     *
     * <p>⚠️ <b>文本格式不做这道检查</b>:纯文本没有 magic number,
     * 「是不是文本」由 {@link MarkdownFileStore} 按内容统计控制字符占比来判断。
     *
     * @param head 文件头若干字节
     * @return true = 像这个格式
     */
    public boolean contentMatches(byte[] head) {
        if (head == null || head.length == 0) {
            return false;
        }
        return switch (this) {
            // ⚠️ PDF 的头是 "%PDF-",但有些生成器会在前面塞一点垃圾 ——
            //    所以不要求它必须在第 0 位,前 1KB 里找到就算数。
            case PDF -> indexOf(head, "%PDF-".getBytes(StandardCharsets.US_ASCII)) >= 0;
            // ⚠️ .docx 是个 zip(「PK\3\4」开头);老式 .doc 是 OLE2 复合文档
            //    (「D0 CF 11 E0 A1 B1 1A E1」开头)。两种都算合法。
            case WORD -> startsWith(head, ZIP_MAGIC) || startsWith(head, OLE2_MAGIC);
            default -> true;
        };
    }

    /** zip 文件头(.docx 就是 zip) */
    private static final byte[] ZIP_MAGIC = {(byte) 0x50, (byte) 0x4B, 0x03, 0x04};

    /** OLE2 复合文档头(老式 .doc) */
    private static final byte[] OLE2_MAGIC = {(byte) 0xD0, (byte) 0xCF, 0x11, (byte) 0xE0,
            (byte) 0xA1, (byte) 0xB1, 0x1A, (byte) 0xE1};

    /** 找子串的位置;没有返回 -1 */
    private static int indexOf(byte[] haystack, byte[] needle) {
        outer:
        for (int i = 0; i + needle.length <= haystack.length; i++) {
            for (int j = 0; j < needle.length; j++) {
                if (haystack[i + j] != needle[j]) {
                    continue outer;
                }
            }
            return i;
        }
        return -1;
    }

    /** 开头是不是这段字节 */
    private static boolean startsWith(byte[] head, byte[] magic) {
        if (head.length < magic.length) {
            return false;
        }
        for (int i = 0; i < magic.length; i++) {
            if (head[i] != magic[i]) {
                return false;
            }
        }
        return true;
    }
}
