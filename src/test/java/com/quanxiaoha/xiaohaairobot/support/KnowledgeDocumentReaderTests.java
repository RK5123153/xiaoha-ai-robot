package com.quanxiaoha.xiaohaairobot.support;

import com.quanxiaoha.xiaohaairobot.enums.ResponseCodeEnum;
import com.quanxiaoha.xiaohaairobot.exception.BizException;
import org.apache.pdfbox.pdmodel.PDDocument;
import org.apache.pdfbox.pdmodel.PDPage;
import org.apache.pdfbox.pdmodel.PDPageContentStream;
import org.apache.pdfbox.pdmodel.common.PDRectangle;
import org.apache.pdfbox.pdmodel.font.PDType1Font;
import org.apache.pdfbox.pdmodel.font.Standard14Fonts;
import org.apache.poi.xwpf.usermodel.XWPFDocument;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.ai.document.Document;

import java.io.IOException;
import java.io.OutputStream;
import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * {@link KnowledgeDocumentReader} 的单元测试 —— 不连数据库、不调 embedding。
 *
 * <p>验的是「按扩展名选对 Reader,并且读出来的内容是对的」:
 * Markdown 读出小节、PDF 按页读、Word 和 txt 整篇读、GBK 的 txt 别读成乱码。
 *
 * <p>⚠️ <b>PDFBox / POI 是传递依赖</b>(Spring AI 的 PDF / Tika Reader 引进来的),
 *    这里直接拿来造测试文件 —— 版本跟着那两个 Reader 走,不用单独声明,
 *    免得升级时和 Tika / PDFBox 打架。
 */
class KnowledgeDocumentReaderTests {

    /** 临时目录 —— 造的 PDF / Word / txt 都落在这儿 */
    @TempDir
    Path tempDir;

    /** 被测对象 */
    private final KnowledgeDocumentReader reader = new KnowledgeDocumentReader(new MarkdownReader());

    /** 业务元数据 —— 每个文档块都该带上 */
    private static final Map<String, Object> METADATA = Map.of(
            "mdStorageId", 42L,
            "originalFileName", "常见问题.md");

    @Test
    @DisplayName("Markdown → 读出小节,标题带层级(category=header_N)")
    void markdownReadsSections() throws IOException {
        Path file = write("faq.md", """
                # 常见问题

                这是开头的一段说明。

                ## 退款政策

                7 天内可无理由退款。

                ## 课程形式

                全是视频讲解。
                """);

        List<Document> documents = reader.read(file, "faq.md", METADATA);

        assertFalse(documents.isEmpty(), "应该读出几个小节");
        // ⚠️ 标题小节带 category=header_N —— 切块时靠它拼面包屑。
        //    ⚠️ 注意:框架是把 category 挂在「标题下面的正文」那一节上,
        //    标题本身不单独成节 —— 所以每个标题都得有正文,才看得到它。
        assertTrue(documents.stream().anyMatch(d -> "header_1".equals(d.getMetadata().get("category"))),
                "应该读出「# 常见问题」这一节");
        assertTrue(documents.stream().anyMatch(d -> "header_2".equals(d.getMetadata().get("category"))),
                "应该读出两个「##」小节");
        // ⚠️ 业务元数据要挂到每个文档块上(删文件时靠 mdStorageId 找向量)
        assertTrue(documents.stream().allMatch(d -> Long.valueOf(42L).equals(d.getMetadata().get("mdStorageId"))),
                "每个文档块都要带 mdStorageId");
    }

    @Test
    @DisplayName("TXT → 整篇读成一个文档块,内容一字不差")
    void txtReadsWholeFile() throws IOException {
        String content = "加入星球都能享受哪些服务呀？\n答:优惠、资料、答疑。\n";
        Path file = write("faq.txt", content);

        List<Document> documents = reader.read(file, "faq.txt", METADATA);

        assertEquals(1, documents.size(), "纯文本是整篇一块");
        assertEquals(content, documents.get(0).getText());
    }

    @Test
    @DisplayName("TXT(GBK 编码)→ 不能读成乱码")
    void txtReadsGbk() throws IOException {
        // ⚠️ 中文 Windows 上「另存为」默认就是 GBK —— 这是最常见的翻车点:
        //    用 UTF-8 硬解不会报错,只会得到一堆「锟斤拷」,然后稳稳地进向量库。
        String content = "加入星球都能享受哪些服务呀？";
        Charset gbk = Charset.forName("GBK");
        Path file = tempDir.resolve("gbk.txt");
        Files.write(file, content.getBytes(gbk));

        List<Document> documents = reader.read(file, "gbk.txt", METADATA);

        assertEquals(1, documents.size());
        assertEquals(content, documents.get(0).getText(), "GBK 的中文要正确解出来");
        assertFalse(documents.get(0).getText().contains("锟"), "不该出现乱码");
    }

    @Test
    @DisplayName("PDF → 按页读,一页一个文档块,页码进元数据")
    void pdfReadsPerPage() throws IOException {
        Path file = tempDir.resolve("faq.pdf");
        writePdf(file, "Page one content", "Page two content");

        List<Document> documents = reader.read(file, "faq.pdf", METADATA);

        assertEquals(2, documents.size(), "两页 → 两个文档块");
        // ⚠️ 框架按版面坐标还原文字,字与字之间会塞进多余的空格 ——
        //    读出来是「Page one content」(整理过),不是「Page    one   content」
        assertTrue(documents.get(0).getText().contains("Page one content"),
                "第一页的内容要读出来,实际:" + documents.get(0).getText());
        assertTrue(documents.get(1).getText().contains("Page two content"),
                "第二页的内容要读出来,实际:" + documents.get(1).getText());
        // ⚠️ 页码进元数据:引用出处能指到第几页
        assertEquals(1, documents.get(0).getMetadata().get("page_number"));
        assertEquals(2, documents.get(1).getMetadata().get("page_number"));
        // ⚠️ 磁盘上的文件名是服务端生成的 UUID —— 不该漏进向量元数据
        assertFalse(documents.get(0).getMetadata().containsKey("file_name"),
                "file_name(磁盘上的 UUID 名)不该进元数据");
    }

    @Test
    @DisplayName("Word(.docx) → 整篇读成一个文档块")
    void wordReadsWholeFile() throws IOException {
        Path file = tempDir.resolve("faq.docx");
        writeDocx(file, "加入星球都能享受哪些服务呀？");

        List<Document> documents = reader.read(file, "faq.docx", METADATA);

        assertEquals(1, documents.size(), "Word 是整篇一块");
        assertTrue(documents.get(0).getText().contains("加入星球"),
                "内容要读出来,实际:" + documents.get(0).getText());
    }

    @Test
    @DisplayName("白名单外的格式 → 抛业务异常(20019)")
    void unsupportedTypeRejected() throws IOException {
        Path file = write("faq.exe", "MZ");

        BizException e = assertThrows(BizException.class,
                () -> reader.read(file, "faq.exe", METADATA));
        assertEquals(ResponseCodeEnum.UNSUPPORTED_FILE_TYPE.getErrorCode(), e.getErrorCode());
    }

    @Test
    @DisplayName("PDF 读出来的文字 → 收拾干净(中文不能被拆成「加 入 星 球」)")
    void normalizesPdfText() {
        // ⚠️ 框架按版面坐标还原文字,中文字宽 12 磅而它按 4 磅一格换算,
        //    于是每个字之间被塞进两三个空格 —— 向量模型看到的是被拆散的中文。
        String messy = "\n加 入 星 球 都 能 享 受 哪 些   服务\n\n\n";
        String cleaned = KnowledgeDocumentReader.normalizePdfText(messy);

        assertEquals("加入星球都能享受哪些服务", cleaned);
        // ⚠️ 英文单词之间的空格要留一个(别把 "Page one" 粘成 "Pageone")
        assertEquals("Page one content", KnowledgeDocumentReader.normalizePdfText("Page    one   content"));
        // ⚠️ 每行前面垫的空格(版面对齐用的)也要去掉
        assertEquals("第一行\n第二行", KnowledgeDocumentReader.normalizePdfText("  第一行  \n   第二行   "));
        // 空文本不能炸
        assertEquals("", KnowledgeDocumentReader.normalizePdfText(null));
        assertEquals("", KnowledgeDocumentReader.normalizePdfText("   "));
    }

    @Test
    @DisplayName("文件不在磁盘上 → 抛异常(别让 NPE 冒到上层)")
    void missingFileRejected() {
        Path missing = tempDir.resolve("not-there.md");
        assertThrows(IllegalStateException.class, () -> reader.read(missing, "not-there.md", METADATA));
    }

    /** 写一个文本文件 */
    private Path write(String name, String content) throws IOException {
        Path file = tempDir.resolve(name);
        Files.writeString(file, content, StandardCharsets.UTF_8);
        return file;
    }

    /**
     * 造一个真的 PDF(每页一行字)。
     *
     * <p>⚠️ <b>只能用标准 14 号字体</b>:它们没有中文字形,写中文会变成一堆乱码
     * (或者干脆抛异常)。所以测试里用英文 —— 这里要验的是「能不能按页读出来」,
     * 不是「中文字形对不对」。
     */
    private void writePdf(Path file, String... lines) throws IOException {
        try (PDDocument document = new PDDocument()) {
            for (String line : lines) {
                PDPage page = new PDPage(PDRectangle.A4);
                document.addPage(page);
                try (PDPageContentStream stream = new PDPageContentStream(document, page)) {
                    stream.beginText();
                    stream.setFont(new PDType1Font(Standard14Fonts.FontName.HELVETICA), 12);
                    stream.newLineAtOffset(50, 750);
                    stream.showText(line);
                    stream.endText();
                }
            }
            document.save(file.toFile());
        }
    }

    /** 造一个真的 .docx */
    private void writeDocx(Path file, String text) throws IOException {
        try (XWPFDocument document = new XWPFDocument();
             OutputStream out = Files.newOutputStream(file)) {
            document.createParagraph().createRun().setText(text);
            document.write(out);
        }
        assertNotNull(file);
    }
}
