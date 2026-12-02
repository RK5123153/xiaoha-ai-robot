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
import java.util.regex.Matcher;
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
     * 链接 / 图片的地址部分。
     *
     * <p>⚠️ <b>允许一层成对的括号</b>:CommonMark 的规则是「地址里可以带成对的括号」
     * ({@code ![图](https://ex.com/a(b).png)} 是合法的),所以这里留了
     * {@code \([^()]*\)} 这一支。
     *
     * <p>⚠️ <b>不支持引用式链接</b>({@code [文字][ref]} + 单独的 {@code [ref]: 地址}):
     * 那种写法在知识库里几乎不出现,为了它多写一套解析不值得。
     */
    private static final String DEST = "(?:[^\\s()<>\\\\]|\\\\.|\\([^()]*\\))+";

    /**
     * 链接语法:{@code [文字](地址 "标题")} 和图片语法:{@code ![说明](地址 "标题")}。
     *
     * <p>⚠️ <b>为什么图片和链接要一起处理</b>:官方 Reader 对这两种语法是同一个毛病 ——
     * 地址都存在节点的属性里(不是子节点),它只收集文字,于是地址整个丢了:
     * <ul>
     *   <li>图片:{@code ![二维码](https://…/qr.png)} → 只剩下「二维码」这三个字,
     *       模型压根不知道图片在哪(客服页发不出二维码);</li>
     *   <li>链接:{@code [试读](https://…)} → 只剩下「试读」两个字,地址同样没了。</li>
     * </ul>
     * 见 {@link #keepUrls(String)}。
     */
    private static final Pattern LINK_PATTERN = Pattern.compile(
            "\\[[^\\]]*]\\(\\s*(?:<([^>\\n]*)>|(" + DEST + "))"
                    + "(?:\\s+(?:\"[^\"]*\"|'[^']*'|\\([^()]*\\)))?\\s*\\)");

    /**
     * CommonMark 允许转义的常用标点 —— 转义之后它们就是普通文字了。
     *
     * <p>⚠️ 少了反斜杠本身:文本里已经有 {@code \} 时,不转义会被当成转义符,
     * 后面的字符就被吃掉了。
     */
    private static final String ESCAPABLE = "\\`*_{}[]()#+-.!|<>~\"";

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
        // ⚠️ 先把链接 / 图片的地址「救回来」再交给 Reader(见 keepUrls 的说明)
        text = keepUrls(text);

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
     * 把链接 / 图片的地址「救回来」—— 官方 Reader 会把它们整个丢掉。
     *
     * <p>⚠️ <b>问题的根子在官方 Reader</b>:{@code MarkdownDocumentReader} 内部是一个
     * commonmark 的 {@code DocumentVisitor},它只覆写了
     * {@code visit(Heading / Text / Code / FencedCodeBlock / ThematicBreak …)},
     * <b>没有 {@code visit(Image)},也没有 {@code visit(Link)}</b>。
     * 而链接和图片的地址在 commonmark 里是<b>节点的属性</b>(不是子节点) ——
     * 于是地址整个丢失,只剩下列号里的文字:
     * <pre>
     *   ![15元新人优惠券](https://img.quanxiaoha.com/…/176222933164217)
     *   → 官方 Reader 解析出来只有「15元新人优惠券」,地址没了
     * </pre>
     * 后果很实在:客服问「怎么加入星球?」,知识库里明明有优惠券二维码,
     * 模型却只能回答一句「扫码加入」—— 它压根不知道图片地址。
     * (官方仓库有对应的 Issue,但一直没修:https://github.com/spring-projects/spring-ai/issues/5144)
     *
     * <p><b>怎么救</b>:在交给 Reader 之前,把这段语法<b>转义成普通文字</b> ——
     * 转义之后 commonmark 不再把它当链接 / 图片,而是一段<b>纯文本</b>
     * ({@code !\[说明](地址)}),Reader 收集文字时就把整段语法(包括地址)一起收下了。
     *
     * <p>⚠️ <b>为什么不是「用行内代码包起来」</b>(那也是常见做法):
     * 官方 Reader 的 {@code visit(Code)} 会把当前小节的 category 改成
     * {@code code_inline} —— <b>把小节所属的标题层级冲掉</b>。
     * 后果是这一节的标题(面包屑)没了,切出来的知识块丢了上下文,
     * 检索时更容易被别的块挤掉(实测:FAQ 里带二维码的那一节就是这么「查不到」的)。
     * 转义没有这个问题:Reader 眼里它就是一段普通文字。
     *
     * <p>⚠️ <b>为什么不能只把地址留下来</b>:官方 Reader 只吐纯文字
     * ({@code ![说明](地址)} → 「说明」),模型看到的是<b>文字</b>,不是 Markdown 语法 ——
     * 那它写出来的答案里就只有一句「扫这个二维码」,地址没了,前端渲染不出图片。
     * 留着整段语法,模型照抄就能输出 {@code ![说明](地址)},
     * 前端直接渲染成图片(见前端的 markdown 渲染器)。
     *
     * <p>⚠️ <b>代价:语法会进向量</b>。地址对语义没用,却占 token、还会稀释 embedding ——
     * 但这是有意的取舍:模型只有看得见地址,才能把二维码发给用户。
     *
     * @param markdown Markdown 原文
     * @return 补过地址的 Markdown
     */
    private static String keepUrls(String markdown) {
        if (markdown == null || markdown.isEmpty()) {
            return "";
        }
        Matcher matcher = LINK_PATTERN.matcher(markdown);
        StringBuilder patched = new StringBuilder(markdown.length() + 64);
        while (matcher.find()) {
            // 尖括号形式(<地址>)和裸地址形式,取到了哪个用哪个
            String url = (matcher.group(1) != null) ? matcher.group(1) : matcher.group(2);
            if (url == null || url.isBlank()) {
                matcher.appendReplacement(patched, Matcher.quoteReplacement(matcher.group()));
                continue;
            }
            // ⚠️ **页内锚点(#章节)不用救**:那是文档自己的目录(如「[一、引言](#sec-1)」),
            //    对用户和模型都没用(点不开、也不是网址)。救回来只会往向量里掺噪音。
            if (url.startsWith("#")) {
                matcher.appendReplacement(patched, Matcher.quoteReplacement(matcher.group()));
                continue;
            }
            // ⚠️ quoteReplacement:地址里可能有 $ 或 \( 之类的字符,
            //    不转义的话 appendReplacement 会把它们当成「分组引用」处理,直接把文本改坏
            matcher.appendReplacement(patched, Matcher.quoteReplacement(escapeMarkdown(matcher.group())));
        }
        matcher.appendTail(patched);
        return patched.toString();
    }

    /**
     * 把一段文字里的 Markdown 特殊字符都转义掉 —— 让 commonmark 当它是**纯文字**。
     *
     * <p>转义之后解析器会把转义符去掉,Reader 收集到的文字就是原文
     * ({@code !\[说明](地址)} → {@code ![说明](地址)})。
     *
     * <p>⚠️ <b>转义哪些字符</b>:CommonMark 规定可转义的是 ASCII 标点。
     * 这里列的是常用的一批(反斜杠、括号、方括号、星号、下划线等)——
     * 地址里出现它们的概率不低(下划线、星号、点),不转义就可能被当成强调 / 列表。
     *
     * @param text 原文
     * @return 转义后的文字
     */
    private static String escapeMarkdown(String text) {
        StringBuilder sb = new StringBuilder(text.length() + 8);
        for (int i = 0; i < text.length(); i++) {
            char c = text.charAt(i);
            if (c < 128 && ESCAPABLE.indexOf(c) >= 0) {
                sb.append('\\');
            }
            sb.append(c);
        }
        return sb.toString();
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
