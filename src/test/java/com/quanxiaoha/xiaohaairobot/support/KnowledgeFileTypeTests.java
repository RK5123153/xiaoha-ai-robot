package com.quanxiaoha.xiaohaairobot.support;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * {@link KnowledgeFileType} 的单元测试 —— 格式白名单就一个地方定义,这里把它钉死。
 */
class KnowledgeFileTypeTests {

    @Test
    @DisplayName("扩展名 → 格式(Markdown / PDF / Word / TXT)")
    void mapsExtensions() {
        assertEquals(KnowledgeFileType.MARKDOWN, KnowledgeFileType.of("常见问题.md"));
        assertEquals(KnowledgeFileType.MARKDOWN, KnowledgeFileType.of("常见问题.markdown"));
        assertEquals(KnowledgeFileType.PDF, KnowledgeFileType.of("常见问题.pdf"));
        assertEquals(KnowledgeFileType.WORD, KnowledgeFileType.of("常见问题.doc"));
        assertEquals(KnowledgeFileType.WORD, KnowledgeFileType.of("常见问题.docx"));
        assertEquals(KnowledgeFileType.TXT, KnowledgeFileType.of("常见问题.txt"));
    }

    @Test
    @DisplayName("大写后缀也算同一个格式(.PDF / .TXT)")
    void caseInsensitive() {
        assertEquals(KnowledgeFileType.PDF, KnowledgeFileType.of("产品FAQ.PDF"));
        assertEquals(KnowledgeFileType.TXT, KnowledgeFileType.of("说明.TXT"));
    }

    @Test
    @DisplayName("白名单外的格式 → null")
    void unsupportedReturnsNull() {
        assertNull(KnowledgeFileType.of("木马.exe"));
        assertNull(KnowledgeFileType.of("压缩包.zip"));
        assertNull(KnowledgeFileType.of("没有后缀"));
        assertNull(KnowledgeFileType.of("faq."));
        assertNull(KnowledgeFileType.of(null));
    }

    @Test
    @DisplayName("支持的扩展名清单 = 白名单")
    void supportedExtensions() {
        assertEquals(Set.of("md", "markdown", "pdf", "doc", "docx", "txt"),
                KnowledgeFileType.supportedExtensions());
    }

    @Test
    @DisplayName("文本格式要查「是不是文本」,二进制格式不用")
    void textBasedFlag() {
        assertTrue(KnowledgeFileType.MARKDOWN.isTextBased());
        assertTrue(KnowledgeFileType.TXT.isTextBased());
        // ⚠️ PDF / Word 本身就是二进制 —— 拿「必须是文本」去卡它们会把好文件全拒掉
        assertFalse(KnowledgeFileType.PDF.isTextBased());
        assertFalse(KnowledgeFileType.WORD.isTextBased());
    }

    @Test
    @DisplayName("文件头签名:PDF 要有 %PDF-,Word 要是 zip 或 OLE2")
    void contentSignature() {
        assertTrue(KnowledgeFileType.PDF.contentMatches("%PDF-1.7\n...".getBytes(StandardCharsets.US_ASCII)));
        assertFalse(KnowledgeFileType.PDF.contentMatches("not a pdf at all".getBytes(StandardCharsets.US_ASCII)));

        // .docx 是 zip
        assertTrue(KnowledgeFileType.WORD.contentMatches(new byte[]{0x50, 0x4B, 0x03, 0x04, 0x00}));
        // 老式 .doc 是 OLE2 复合文档
        assertTrue(KnowledgeFileType.WORD.contentMatches(
                new byte[]{(byte) 0xD0, (byte) 0xCF, 0x11, (byte) 0xE0, (byte) 0xA1, (byte) 0xB1, 0x1A, (byte) 0xE1}));
        assertFalse(KnowledgeFileType.WORD.contentMatches("plain text".getBytes(StandardCharsets.US_ASCII)));

        // ⚠️ 文本格式没有 magic number —— 一律放行,「是不是文本」由内容统计管
        assertTrue(KnowledgeFileType.MARKDOWN.contentMatches("anything".getBytes(StandardCharsets.US_ASCII)));
        assertTrue(KnowledgeFileType.TXT.contentMatches("anything".getBytes(StandardCharsets.US_ASCII)));
    }

    @Test
    @DisplayName("落盘用的扩展名(主扩展名)")
    void primaryExtension() {
        assertEquals("md", KnowledgeFileType.MARKDOWN.primaryExtension());
        assertEquals("pdf", KnowledgeFileType.PDF.primaryExtension());
        assertEquals("doc", KnowledgeFileType.WORD.primaryExtension());
        assertEquals("txt", KnowledgeFileType.TXT.primaryExtension());
    }
}
