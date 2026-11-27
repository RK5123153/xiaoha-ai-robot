package com.quanxiaoha.xiaohaairobot.support;

import cn.hutool.core.collection.CollUtil;
import org.springframework.ai.document.Document;
import org.springframework.ai.reader.markdown.MarkdownDocumentReader;
import org.springframework.ai.reader.markdown.config.MarkdownDocumentReaderConfig;
import org.springframework.core.io.ByteArrayResource;
import org.springframework.stereotype.Component;

import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;

/**
 * Markdown 读取器 —— 把 {@code .md} 问答文件解析成 Spring AI 的 {@link Document} 集合。
 *
 * <p>⚠️ <b>底层是 Spring AI 的 {@link MarkdownDocumentReader}(底层 commonmark 解析器)</b>,
 * 不自己写正则去解析 Markdown:围栏代码块、setext 标题(文字下面跟一排 {@code ---})、
 * 水平线、列表嵌套这些坑 commonmark 早就踩平了,自己搓一遍只会再写出一堆边界 bug。
 *
 * <p>解析出来的每个 {@code Document} 带这些元数据:
 * <ul>
 *   <li>{@code category}:{@code header_2} / {@code header_3}…(标题层级)、{@code code_block}、
 *       {@code blockquote},没有就是普通段落;</li>
 *   <li>{@code title}:该节标题的文字(普通段落没有)。</li>
 * </ul>
 */
@Component
public class MarkdownReader {

    /**
     * YAML front matter 里的一行:{@code key: value}。
     *
     * <p>⚠️ front matter 是给渲染器看的元信息(title / tags / date),<b>不是知识内容</b> ——
     * 把它一起向量化,等于往向量里掺了一段「谁都没问过」的噪音。
     */
    private static final Pattern FRONT_MATTER_KEY = Pattern.compile("^[A-Za-z_][A-Za-z0-9_.\\-]*\\s*:.*$");

    /**
     * 把 Markdown 原文读成小节集合。
     *
     * @param markdown  Markdown 原文(UTF-8)
     * @param metadatas 附加到每个小节上的元数据(比如文件 ID、原始文件名)
     * @return 小节列表(顺序 = 原文顺序)
     */
    public List<Document> loadMarkdown(String markdown, Map<String, Object> metadatas) {
        String text = stripFrontMatter((markdown == null) ? "" : markdown);

        // MarkdownDocumentReader 阅读器配置类
        MarkdownDocumentReaderConfig.Builder configBuilder = MarkdownDocumentReaderConfig.builder()
                // 遇到水平线 --- → 断一节(很多问答文档拿它分隔一问一答)
                .withHorizontalRuleCreateDocument(true)
                // 代码块单独成文档(不混进正文那一节)
                .withIncludeCodeBlock(false)
                // 引用块单独成文档
                .withIncludeBlockquote(false);

        // 添加自定义元数据，如文件名称
        if (CollUtil.isNotEmpty(metadatas)) {
            configBuilder.withAdditionalMetadata(metadatas);
        }

        // 新建 MarkdownDocumentReader 阅读器
        MarkdownDocumentReader reader = new MarkdownDocumentReader(
                new ByteArrayResource(text.getBytes(StandardCharsets.UTF_8)), configBuilder.build());

        // 读取并转换为 Document 文档集合
        return reader.get();
    }

    /**
     * 剥掉 YAML front matter(文件头那圈 {@code ---})。
     *
     * <p>⚠️ <b>别把「以 {@code ---} 开头的普通文档」误当成 front matter</b>:
     * 那圈 {@code ---} 可能是分割线。所以只有当中间的每一行都长得像
     * {@code key: value}(或空行、缩进、列表项)时,才认定它是 front matter。
     *
     * @param text 全文
     * @return 剥掉 front matter 之后的正文;不是 front matter 就原样返回
     */
    private static String stripFrontMatter(String text) {
        String[] lines = text.split("\n", -1);
        if (lines.length < 2 || !lines[0].trim().equals("---")) {
            return text;
        }
        for (int i = 1; i < lines.length; i++) {
            String raw = lines[i];
            String line = raw.trim();
            if (line.equals("---")) {
                // 找到闭合 → 整段丢掉
                return String.join("\n", java.util.Arrays.copyOfRange(lines, i + 1, lines.length));
            }
            if (line.isEmpty()) {
                continue;
            }
            // 缩进行(YAML 嵌套)和列表项也算 front matter 的内容
            if (raw.startsWith(" ") || raw.startsWith("\t") || line.startsWith("- ")) {
                continue;
            }
            // 不是 key: value → 这不是 front matter,原样返回
            if (!FRONT_MATTER_KEY.matcher(line).matches()) {
                return text;
            }
        }
        return text;
    }
}
