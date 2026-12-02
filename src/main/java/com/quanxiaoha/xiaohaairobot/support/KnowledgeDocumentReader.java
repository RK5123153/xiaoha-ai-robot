package com.quanxiaoha.xiaohaairobot.support;

import com.quanxiaoha.xiaohaairobot.enums.ResponseCodeEnum;
import com.quanxiaoha.xiaohaairobot.exception.BizException;
import lombok.extern.slf4j.Slf4j;
import org.springframework.ai.document.Document;
import org.springframework.ai.reader.TextReader;
import org.springframework.ai.reader.pdf.PagePdfDocumentReader;
import org.springframework.ai.reader.pdf.config.PdfDocumentReaderConfig;
import org.springframework.ai.reader.tika.TikaDocumentReader;
import org.springframework.core.io.ByteArrayResource;
import org.springframework.core.io.FileSystemResource;
import org.springframework.core.io.Resource;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.Charset;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;

/**
 * 知识库文件读取器 —— <b>按扩展名选对应的 Reader</b>,把文件读成 Spring AI 的
 * {@link Document} 集合。
 *
 * <p>各格式用的底层组件(都是 Spring AI 现成的,别自己搓):
 * <ul>
 *   <li><b>Markdown</b> —— {@link MarkdownReader}(底层 commonmark),能解析出标题层级;</li>
 *   <li><b>PDF</b> —— {@link PagePdfDocumentReader}(底层 PDFBox),<b>按页</b>读;</li>
 *   <li><b>Word</b> —— {@link TikaDocumentReader}(底层 Apache Tika),整篇读;</li>
 *   <li><b>TXT</b> —— {@link TextReader},整篇读。</li>
 * </ul>
 *
 * <p>⚠️ <b>Reader 只负责「读出文本」,切块是 {@link MarkdownChunker} 的事</b>:
 * PDF 的一页、Word 的一整篇,进来都还只是「文档块」,超长的再交给 Token 切分器拆。
 * 所以各格式的最终块数 = 「Reader 读出的块数」经过一次 Token 切分之后的结果。
 *
 * <p>⚠️ <b>业务元数据(文件 ID、原始文件名)统一在这里附加</b>:
 * 各 Reader 都不支持「传一份元数据进去」,所以都是读完之后合并
 * (Reader 自带的元数据保留 —— 比如 PDF 的页码 {@code page_number})。
 * 文件 ID 必须留着:<b>删文件时靠它找出并清掉这个文件的向量</b>。
 */
@Component
@Slf4j
public class KnowledgeDocumentReader {

    /**
     * GBK —— 中文 Windows 上「记事本另存为」默认的编码。
     *
     * <p>⚠️ <b>不是所有 .txt 都是 UTF-8</b>:老文档、从别的系统导出的纯文本,
     * 十有八九是 GBK。用 UTF-8 硬解会得到一堆「锟斤拷」—— 内容看着像乱码,
     * 但向量照样写进库了,检索出来的答案也就是乱的。
     */
    private static final Charset GBK = Charset.forName("GBK");

    /**
     * 「两个中文字符之间的空格」。
     *
     * <p>⚠️ 范围里带了中文标点(「」、《》)和全角符号 —— 它们和汉字一样是「一个字宽」,
     * PDF 里同样会被拆开。
     */
    private static final Pattern SPACE_BETWEEN_CJK = Pattern.compile(
            "(?<=[\\u4e00-\\u9fff\\u3000-\\u303f\\uff00-\\uffef]) +(?=[\\u4e00-\\u9fff\\u3000-\\u303f\\uff00-\\uffef])");

    /** Markdown 读取器 */
    private final MarkdownReader markdownReader;

    public KnowledgeDocumentReader(MarkdownReader markdownReader) {
        this.markdownReader = markdownReader;
    }

    /**
     * 按扩展名选 Reader,把文件读成文档块集合。
     *
     * @param file           文件在磁盘上的位置
     * @param originalFileName 原始文件名(用来判格式)
     * @param metadatas      附加到每个文档块上的业务元数据(文件 ID、原始文件名……)
     * @return 文档块集合(顺序 = 原文顺序)
     * @throws BizException 格式不支持
     * @throws IOException   读文件失败
     */
    public List<Document> read(Path file, String originalFileName, Map<String, Object> metadatas)
            throws IOException {
        KnowledgeFileType type = KnowledgeFileType.of(originalFileName);
        if (type == null) {
            throw new BizException(ResponseCodeEnum.UNSUPPORTED_FILE_TYPE);
        }
        if (!Files.isRegularFile(file)) {
            throw new IllegalStateException("文件不存在:" + file);
        }

        List<Document> documents = switch (type) {
            case MARKDOWN -> readMarkdown(file);
            case PDF -> readPdf(file);
            case WORD -> readWord(file);
            case TXT -> readTxt(file);
        };

        // ⚠️ <b>空白的块要丢掉</b>:PDF 里可能夹一页白纸,Word 可能是个空文档 ——
        //    这种块切出来也是空的,留着只会占一个向量。
        List<Document> nonBlank = documents.stream()
                .filter(doc -> doc.getText() != null && !doc.getText().isBlank())
                .toList();
        log.info("[reader] 文件 {} 按 {} 读出 {} 个文档块(去掉空白后 {} 个)",
                originalFileName, type, documents.size(), nonBlank.size());
        return withMetadata(nonBlank, metadatas);
    }

    /**
     * Markdown —— 读成小节(带标题层级,切块时能拼出面包屑)。
     *
     * <p>⚠️ <b>编码要自己判</b>:文件在磁盘上是什么编码,和扩展名没关系 ——
     * 见 {@link #detectCharset(byte[])}。
     */
    private List<Document> readMarkdown(Path file) throws IOException {
        byte[] bytes = Files.readAllBytes(file);
        String text = new String(bytes, detectCharset(bytes));
        return markdownReader.loadMarkdown(text, Map.of());
    }

    /**
     * PDF —— <b>按页</b>读,一页一个文档块。
     *
     * <p>⚠️ {@code pagesPerDocument} 默认就是 1(一页一块):按页切是这几份文档里
     * 最贴近「人怎么翻 PDF」的粒度 —— 一页就是一个话题,检索时命中一页,
     * 上下文也刚好是完整的一页。合页(几页并一块)反而会让一块横跨两个话题。
     */
    private List<Document> readPdf(Path file) {
        Resource resource = new FileSystemResource(file);
        PagePdfDocumentReader reader = new PagePdfDocumentReader(resource,
                PdfDocumentReaderConfig.builder().build());
        List<Document> documents = reader.get();
        // ⚠️ 框架的 PDF Reader 按版面还原文字,会在字与字之间塞进多余的空格
        //    (见 normalizePdfText 的说明)—— 中文尤其吃亏,得收拾一下再入库
        return documents.stream()
                .map(doc -> Document.builder()
                        .text(normalizePdfText(doc.getText()))
                        .metadata(doc.getMetadata())
                        .build())
                .toList();
    }

    /**
     * 把 PDF 读出来的文本「收拾」一下。
     *
     * <p>⚠️ <b>为什么需要这一步</b>:框架的 PDF Reader 是<b>按版面坐标</b>还原文字的
     * —— 它把每个字按「横坐标 ÷ 4 磅」换算成这一行里的第几格。
     * 中文字宽 12 磅,一格只放得下 4 磅,于是每个字之间被塞进两三个空格:
     * <pre>
     *   原文:加入星球都能享受哪些服务
     *   读出:加 入 星 球 都 能 享 受 哪 些 服 务
     * </pre>
     * 向量模型看到的是「加 入 星 球」这种被拆散的中文 —— 语义还在,噪声也不小
     * (同一个问题,一个字里多了空格,向量就离了一点)。
     *
     * <p>⚠️ <b>只对 PDF 做这一步</b>:Word / txt 读出来是干净的文本,
     * 走同一套「压缩空格」的规则反而可能把有意义的排版吃掉。
     *
     * @param text PDF 读出来的原始文本
     * @return 收拾过的文本
     */
    static String normalizePdfText(String text) {
        if (text == null || text.isBlank()) {
            return "";
        }
        // ① 行内连续的空格压成一个(英文单词之间留一个就够)
        String normalized = text.replaceAll("[ \\t\\u00A0]{2,}", " ");
        // ② 中文之间的空格直接去掉(中文本来就不用空格分词)
        normalized = SPACE_BETWEEN_CJK.matcher(normalized).replaceAll("");
        // ③ 每行的首尾空白去掉 —— 版面还原时每行前面都垫着一串空格(对齐用的),
        //    留着就是往向量里掺噪音
        normalized = normalized.replaceAll("(?m)^[ \\t]+", "").replaceAll("(?m)[ \\t]+$", "");
        // ④ 连续空行压成一行,首尾空白去掉
        return normalized.replaceAll("\\n{3,}", "\n\n").strip();
    }

    /**
     * Word —— 底层 Apache Tika,整篇读成一个文档块。
     *
     * <p>⚠️ Tika 是通用解析框架:{@code .doc} / {@code .docx} / {@code .ppt} /
     * {@code .html} 都能解。本项目只放行 Word,但用 Tika 意味着以后加格式
     * 基本不用改代码。
     */
    private List<Document> readWord(Path file) {
        Resource resource = new FileSystemResource(file);
        TikaDocumentReader reader = new TikaDocumentReader(resource);
        return reader.get();
    }

    /**
     * TXT —— 整篇读成一个文档块。
     *
     * <p>⚠️ <b>不做任何 Markdown 解析</b>:纯文本就是纯文本。
     * 真要在 txt 里分节,让运营写成 Markdown 再传 {@code .md} 就行 ——
     * 同一份内容走两条路、切出来的块还不一样,是给自己找麻烦。
     */
    private List<Document> readTxt(Path file) throws IOException {
        byte[] bytes = Files.readAllBytes(file);
        Charset charset = detectCharset(bytes);
        // ⚠️ 用 ByteArrayResource:字节已经读进来了,别再从磁盘读第二遍
        TextReader reader = new TextReader(new ByteArrayResource(bytes));
        reader.setCharset(charset);
        return reader.get();
    }

    /**
     * 猜文件是什么编码 —— <b>先按 UTF-8 严格解,解不了再退到 GBK</b>。
     *
     * <p>⚠️ <b>为什么不能直接用 UTF-8 解</b>:Java 的 {@code new String(bytes, UTF_8)}
     * 解不出来时<b>不报错</b>,而是拿 {@code U+FFFD} 顶上 —— 一份 GBK 的中文文档
     * 会变成一堆「锟斤拷」,还稳稳当当地进了向量库。宁可多试一种编码。
     *
     * <p>⚠️ <b>为什么严格解</b>:用「替换」策略的话,任何一段非法字节都会被悄悄吃掉,
     * 永远走不到 GBK 那一支。这里显式设成 {@code REPORT},解不了就抛出来。
     *
     * @param bytes 文件内容
     * @return 识别出来的编码
     */
    private static Charset detectCharset(byte[] bytes) {
        try {
            StandardCharsets.UTF_8.newDecoder()
                    .onMalformedInput(CodingErrorAction.REPORT)
                    .onUnmappableCharacter(CodingErrorAction.REPORT)
                    .decode(ByteBuffer.wrap(bytes));
            return StandardCharsets.UTF_8;
        } catch (CharacterCodingException e) {
            log.info("[reader] 文件不是 UTF-8,按 GBK 解");
            return GBK;
        }
    }

    /**
     * 把业务元数据附加到每个文档块上(合并 Reader 自带的元数据)。
     *
     * <p>⚠️ <b>先保留 Reader 自带的,再盖上业务元数据</b>:PDF 自带的 {@code page_number}
     * 是有用信息(引用出处能指到第几页),别被覆盖掉。
     *
     * <p>⚠️ <b>但 {@code file_name} 要丢掉</b>:那是 PDF Reader 记的<b>磁盘上的文件名</b>
     * (服务端生成的 UUID),不是用户认识的那个名字 —— 把它带进向量元数据,
     * 前端展示「引用出处」时看到的就是一串没头没尾的 UUID。
     * 用户认识的名字在业务元数据 {@code originalFileName} 里。
     *
     * @param documents Reader 读出来的文档块
     * @param metadatas 业务元数据
     * @return 附加完元数据的文档块
     */
    private static List<Document> withMetadata(List<Document> documents, Map<String, Object> metadatas) {
        if (metadatas == null || metadatas.isEmpty()) {
            return documents;
        }
        return documents.stream()
                .map(doc -> {
                    Map<String, Object> merged = new HashMap<>(doc.getMetadata());
                    merged.remove(PagePdfDocumentReader.METADATA_FILE_NAME);
                    merged.putAll(metadatas);
                    return Document.builder()
                            .text(doc.getText())
                            .metadata(merged)
                            .build();
                })
                .toList();
    }
}
