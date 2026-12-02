package com.quanxiaoha.xiaohaairobot.support;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.ai.document.Document;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * {@link MarkdownReader} 的单元测试 —— 不连数据库、不调 embedding。
 *
 * <p>重点验一件事:<b>链接和图片的地址不能丢</b>。
 *
 * <p>⚠️ 官方 {@code MarkdownDocumentReader} 只收集文字,地址存在节点属性里,它压根不读 ——
 * 于是「知识库里有二维码,客服却发不出来」。这个坑必须钉死:哪天框架修好了、
 * 或者有人把这段补丁删了,测试会立刻红。
 */
class MarkdownReaderTests {

    /** 解析 Markdown(只关心文本,不看元数据) */
    private static String parse(String markdown) {
        List<Document> documents = new MarkdownReader().loadMarkdown(markdown, Map.of());
        StringBuilder sb = new StringBuilder();
        for (Document document : documents) {
            if (sb.length() > 0) {
                sb.append('\n');
            }
            sb.append(document.getText());
        }
        return sb.toString();
    }

    @Test
    @DisplayName("图片的地址不能丢(客服要靠它把二维码发给用户)")
    void keepsImageUrl() {
        String markdown = """
                ### 如何加入星球呢？

                微信扫描下面的优惠券就能加入，还能节省 15元哈：

                ![15元新人优惠券](https://img.quanxiaoha.com/quanxiaoha/176222933164217)
                """;

        String text = parse(markdown);
        assertTrue(text.contains("https://img.quanxiaoha.com/quanxiaoha/176222933164217"),
                "图片地址必须留在文档里,实际解析出: " + text);
        assertTrue(text.contains("15元新人优惠券"), "图片的说明文字也要留着");
    }

    @Test
    @DisplayName("链接的地址同样不能丢(官方 Reader 一样会丢)")
    void keepsLinkUrl() {
        String markdown = """
                ### 星球目前有几个项目？

                试读链接：[点这里](https://www.quanxiaoha.com/column/10000.html)
                """;

        String text = parse(markdown);
        assertTrue(text.contains("https://www.quanxiaoha.com/column/10000.html"),
                "链接地址必须留在文档里,实际解析出: " + text);
        assertTrue(text.contains("点这里"), "链接文字也要留着");
    }

    @Test
    @DisplayName("图片的整段语法要留着(模型照抄就能输出 Markdown 图片语法)")
    void keepsWholeImageSyntax() {
        // ⚠️ 官方 Reader 只吐纯文字:![优惠券](地址) → 「优惠券」,地址和语法一起没了。
        //    我们把整段语法换成「行内代码」再交给它 —— 内容原样保留,
        //    模型看到的就是它该照抄的那副样子,前端才渲染得出图片。
        String text = parse("![优惠券](https://img.quanxiaoha.com/a.png)");

        assertTrue(text.contains("![优惠券](https://img.quanxiaoha.com/a.png)"),
                "整段图片语法要留着,实际解析出: " + text);
    }

    @Test
    @DisplayName("说明文字和地址都在(模型既看得懂说的是啥,也能给出地址)")
    void keepsAltTextAndUrl() {
        String text = parse("![优惠券](https://img.quanxiaoha.com/a.png)");

        assertTrue(text.contains("优惠券"), "图片的说明文字要留着,实际解析出: " + text);
        assertTrue(text.contains("https://img.quanxiaoha.com/a.png"), "图片地址要留着,实际解析出: " + text);
    }

    @Test
    @DisplayName("带标题的链接 / 地址里带成对括号 → 也要救回来")
    void keepsUrlWithTitleAndParentheses() {
        String markdown = """
                ![图](https://ex.com/a(b).png)

                [文字](https://ex.com/page "这是标题")
                """;

        String text = parse(markdown);
        assertTrue(text.contains("https://ex.com/a(b).png"), "带括号的地址要救回来,实际: " + text);
        assertTrue(text.contains("https://ex.com/page"), "带标题的地址要救回来,实际: " + text);
    }

    @Test
    @DisplayName("尖括号形式的地址(<地址>)→ 也要救回来")
    void keepsAngleBracketUrl() {
        String text = parse("![图](<https://ex.com/a b.png>)");
        assertTrue(text.contains("https://ex.com/a b.png"), "尖括号形式的地址要救回来,实际: " + text);
    }

    @Test
    @DisplayName("页内锚点(#章节)→ 不救(那是文档自己的目录,救回来只会往向量里掺噪音)")
    void skipsAnchorOnlyLinks() {
        String text = parse("- [一、引言](#sec-1)\n- [二、核心概念](#sec-2)");

        assertFalse(text.contains("#sec-1"), "页内锚点不该被救回来,实际解析出: " + text);
        assertTrue(text.contains("一、引言"), "目录文字要留着,实际解析出: " + text);
    }

    @Test
    @DisplayName("没有链接的普通文本 → 原样解析,一个字都不多")
    void plainTextUntouched() {
        String markdown = """
                ## 退款政策

                购买后 7 天内可以无理由退款。
                """;

        String text = parse(markdown);
        assertTrue(text.contains("购买后 7 天内可以无理由退款。"));
        assertFalse(text.contains("`"), "没有链接就不该凭空多出反引号,实际: " + text);
    }

    @Test
    @DisplayName("裸链接(不是 Markdown 语法)本来就留着 → 别重复处理")
    void bareUrlNotDuplicated() {
        String markdown = "试读链接：https://www.quanxiaoha.com/column/10000.html。";

        String text = parse(markdown);
        assertEquals(1, countOf(text, "https://www.quanxiaoha.com/column/10000.html"),
                "裸链接只该出现一次,实际解析出: " + text);
    }

    /** 数一数某段文本在字符串里出现了几次 */
    private static int countOf(String text, String target) {
        int count = 0;
        int index = text.indexOf(target);
        while (index >= 0) {
            count++;
            index = text.indexOf(target, index + target.length());
        }
        return count;
    }
}
