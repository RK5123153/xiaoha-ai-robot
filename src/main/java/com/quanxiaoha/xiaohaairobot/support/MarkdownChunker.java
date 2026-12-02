package com.quanxiaoha.xiaohaairobot.support;

import com.quanxiaoha.xiaohaairobot.config.CustomerServiceProperties;
import org.springframework.ai.document.Document;
import org.springframework.ai.tokenizer.JTokkitTokenCountEstimator;
import org.springframework.ai.tokenizer.TokenCountEstimator;
import org.springframework.ai.transformer.splitter.TokenTextSplitter;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

/**
 * 知识块切块器 —— 把「文档块」变成最终的知识块,每块拿去做一个向量。
 *
 * <p>⚠️ <b>分工</b>:文件怎么解析是 {@link KnowledgeDocumentReader} 的事
 * (Markdown 交给 commonmark、PDF 按页、Word 和 txt 整篇),这里只管<b>切块策略</b> ——
 * 这块是本项目的检索调优,没有现成依赖能直接套:
 * <ol>
 *   <li><b>带上面包屑</b>:块的内容是「标题路径 &gt; 退款政策」+ 正文,
 *       光看正文可能不知道在讲什么,而且父标题常常就是关键信息;</li>
 *   <li><b>太长就拆开</b>:用框架的 {@link TokenTextSplitter}(按 token 切、在标点处断开);</li>
 *   <li><b>拆开的相邻两片留重叠</b>:问句常落在被拆开的两半之间
 *       (「那退款呢」正好接在上一段末尾),重叠能明显提高召回;</li>
 *   <li><b>太碎的尾巴并回前一片</b>:同一节被拆开后多出来的一小片确实是碎片。</li>
 * </ol>
 *
 * <p>⚠️ <b>切块质量直接决定检索质量</b>:块切得不好,再好的 embedding 也检索不出来。
 *
 * <p>⚠️ <b>各格式共用这一套切分策略</b>:
 * Markdown 靠标题分节(PDF / Word / txt 没有标题,就是一个大块),
 * 但「太长就拆开 / 留重叠 / 尾巴并回前一片」这几条对所有格式都适用 ——
 * PDF 的一页、Word 的一整篇,超长了都是这么拆的。
 */
@Component
public class MarkdownChunker {

    /** 切分器(框架的:按 token 切、在标点处断开) */
    private final TokenTextSplitter splitter;

    /** token 估算器(框架的,和切分器用的是同一套分词) */
    private final TokenCountEstimator estimator;

    /** 相邻块的重叠字符数 */
    private final int overlapChars;

    /** 小于这个字符数的块会被并到前一块(避免碎块) */
    private final int minChunkChars;

    /** 要不要做 Token 切分(关掉 = 一节 = 一块,只留结构化切分) */
    private final boolean tokenSplitEnabled;

    /**
     * ⚠️ 收<b>整个</b> {@link CustomerServiceProperties},不要只收 {@code Vectorize}:
     * {@code Vectorize} 是配置类的嵌套类,Spring 不会把它单独注册成 bean
     * (启动会报 "Consider defining a bean of type 'CustomerServiceProperties$Vectorize'")。
     *
     * @param properties 智能客服的配置
     */
    public MarkdownChunker(CustomerServiceProperties properties) {
        CustomerServiceProperties.Vectorize config = properties.getVectorize();
        int chunkTokens = Math.max(100, config.getChunkTokens());
        this.splitter = TokenTextSplitter.builder()
                // ⚠️ 目标大小按 <b>token</b> 算(embedding 模型的上限也是 token,按字符算容易踩线)
                .withChunkSize(chunkTokens)
                // ⚠️ 标点截断的最小字符数 —— 不配的话框架默认 350(字符),
                //    而块的大小是按 token 算的:块比 350 字符还短时,
                //    框架<b>根本不会在标点处断</b>,只能按 token 的硬边界切 ——
                //    「Vite 4、Ant Design Vue、Tailwindcss……」这种清单会被拦腰截断。
                //    这里让它跟着块大小走(折半),标点截断才是活的(见 resolveMinChunkSizeChars)
                .withMinChunkSizeChars(resolveMinChunkSizeChars(config.getMinChunkSizeChars(), chunkTokens))
                // ⚠️ <b>不要丢内容</b>:框架默认会把短于 5 个字符的碎片直接丢掉
                //    (「短。」这种一节的完整回答就没了)—— 碎片合不合得回去由下面那段逻辑管
                .withMinChunkLengthToEmbed(1)
                // ⚠️ 标点:框架默认只有英文的 . ? ! 和换行,中文的 。！？ 不在里面 ——
                //    不配的话中文正文只能按换行切,块会被切得很生硬
                .withPunctuationMarks(List.of('.', '?', '!', '\n', '。', '！', '？', ';', '；', ',', '，'))
                .build();
        this.estimator = new JTokkitTokenCountEstimator();
        this.overlapChars = Math.max(0, config.getChunkOverlapChars());
        this.minChunkChars = Math.max(0, config.getMinChunkChars());
        this.tokenSplitEnabled = config.isTokenSplitEnabled();
    }

    /**
     * 标点截断的最小字符数 —— 配 0 就按块大小自动折半。
     *
     * <p>⚠️ <b>为什么不能直接用框架的默认值(350 字符)</b>:
     * 框架里块的大小按 <b>token</b> 算,这个阈值按 <b>字符</b> 算 —— 两个单位对不上。
     * 一块 250 token 的中文正文大约 250~375 字符,框架要在
     * 「最后一个标点的位置 &gt; 阈值」时才肯在标点处断:350 这个阈值<b>几乎永远不成立</b>,
     * 于是块只能按 token 的硬边界切开 —— 清单被拦腰截断(「Deepseek、Function Call、RAG…」
     * 这种半截内容进了向量,谁也猜不出它说的是哪个项目)。
     *
     * <p>折半是个稳的起点:块还没攒到半个块长之前不许切,之后优先切在最近的标点上。
     *
     * <p>⚠️ <b>手动配的值最多只能让切分更碎,不能更粗</b>(夹到块大小的一半):
     * 配得再大,标点截断就<b>静默失效</b>了 —— 不报错,只是块被切得越来越生硬,
     * 这种坏配置最难查,所以干脆夹住。
     *
     * @param configured 配置的值(0 = 自动)
     * @param chunkTokens 块的目标大小(token)
     * @return 传给框架的阈值(字符)
     */
    private static int resolveMinChunkSizeChars(int configured, int chunkTokens) {
        int max = chunkTokens / 2;
        if (configured <= 0) {
            return max;
        }
        return Math.min(configured, max);
    }

    /**
     * 一个块。
     *
     * @param index      块序号(从 0 开始,原文里的顺序)
     * @param heading    标题路径(面包屑),比如「常见问题 &gt; 退款政策」;没有标题就是空串
     * @param content    块正文(标题路径 + 原文内容)
     * @param tokenCount 估算的 token 数
     */
    public record Chunk(int index, String heading, String content, int tokenCount) {
    }

    /**
     * 把文档块集合切成最终的块。
     *
     * <p>⚠️ <b>Markdown 解析出来的小节有三种</b>(见 {@link MarkdownReader}),这里按三种分别处理:
     * <ol>
     *   <li><b>标题小节</b>({@code category=header_N}):开一个新块,顺便更新标题栈(面包屑);</li>
     *   <li><b>代码块 / 引用块</b>({@code category=code_block / blockquote}):并进<b>当前块</b> ——
     *       它们本来就是这一节的一部分,单独成块会把一节问答题拆得七零八落;</li>
     *   <li><b>没有分类的小节</b>:全文开头,或者水平线之后 ——
     *       解析器在水平线那里把标题信息丢了,这时候<b>宁可不要面包屑</b>,
     *       也不能把上一节的标题安到它头上(那是在骗检索)。</li>
     * </ol>
     *
     * <p>⚠️ <b>PDF / Word / txt 的文档块也走这一条</b>:它们没有 {@code category}
     * (不是 Markdown 解析出来的),所以每个文档块自成一个块 —— PDF 是一页一块、
     * Word 和 txt 是整篇一块,块内再按 token 拆。
     *
     * @param sections {@link KnowledgeDocumentReader} 解析出来的文档块
     * @return 块列表(顺序 = 原文顺序);没有内容返回空列表
     */
    public List<Chunk> chunk(List<Document> sections) {
        List<Chunk> chunks = new ArrayList<>();
        if (sections == null || sections.isEmpty()) {
            return chunks;
        }

        // 标题栈:level → 标题文字(小节的元数据里带着自己的标题和层级)
        String[] stack = new String[7];

        // 正在攒的块(攒完再按长度拆开)
        StringBuilder current = null;
        String currentHeading = "";

        for (Document section : sections) {
            String text = section.getText();
            if (text == null || text.isBlank()) {
                continue;
            }
            int level = headerLevel(section);

            if (level > 0) {
                // ── 标题小节:收尾上一块,开新块 ──────────────────
                flush(chunks, current, currentHeading);
                stack[level] = title(section);
                // 更深的层级清掉(换个分支了)
                for (int i = level + 1; i < stack.length; i++) {
                    stack[i] = null;
                }
                currentHeading = headingPath(stack);
                current = new StringBuilder(text);
            } else if (section.getMetadata().get("category") == null) {
                // ── 没有分类:标题上下文已经丢了,另起一块(面包屑留空)──
                flush(chunks, current, currentHeading);
                clear(stack);
                currentHeading = "";
                current = new StringBuilder(text);
            } else {
                // ── 代码块 / 引用块 / 行内代码:并进当前块 ──────────
                if (current == null) {
                    // ⚠️ **行内代码会把小节的 category 冲掉**(官方 Reader 的 visit(Code)
                    //    就这么写的),但标题文字还在 title 元数据里 ——
                    //    这一节仍然是「某个标题下的内容」,不能把标题丢了:
                    //    标题一丢,块就少了上下文,检索时更容易被别的块挤掉
                    //    (实测:FAQ 里带二维码的那一节就是这么「查不到」的)。
                    currentHeading = title(section);
                    current = new StringBuilder();
                }
                current.append("\n\n").append(text);
            }
        }
        flush(chunks, current, currentHeading);
        return chunks;
    }

    /** 收尾当前块:太长就拆开,加上面包屑,写进结果 */
    private void flush(List<Chunk> chunks, StringBuilder current, String heading) {
        if (current == null || current.isEmpty()) {
            return;
        }
        for (String piece : splitBody(current.toString())) {
            // 标题路径 + 正文:检索时这段文本整体参与向量化,块才带得上上下文
            String content = heading.isEmpty() ? piece : heading + "\n" + piece;
            chunks.add(new Chunk(chunks.size(), heading, content, estimator.estimate(content)));
        }
    }

    /** 清空标题栈 */
    private static void clear(String[] stack) {
        Arrays.fill(stack, null);
    }

    /**
     * 小节的层级 —— {@code category=header_2} → 2;不是标题返回 -1。
     *
     * <p>⚠️ 这是 {@link MarkdownReader} 约定的元数据:标题小节带 {@code category=header_N}
     * 和 {@code title},代码块/引用块/普通段落不带(或者带别的 category)。
     */
    private static int headerLevel(Document section) {
        Object category = section.getMetadata().get("category");
        if (category == null) {
            return -1;
        }
        String value = String.valueOf(category);
        if (!value.startsWith("header_")) {
            return -1;
        }
        try {
            int level = Integer.parseInt(value.substring("header_".length()));
            return (level >= 1 && level <= 6) ? level : -1;
        } catch (NumberFormatException e) {
            return -1;
        }
    }

    /** 小节的标题文字 */
    private static String title(Document section) {
        Object title = section.getMetadata().get("title");
        return (title == null) ? "" : String.valueOf(title).strip();
    }

    /** 标题栈 → 面包屑路径(用「 &gt; 」连) */
    private static String headingPath(String[] stack) {
        StringBuilder path = new StringBuilder();
        for (int i = 1; i < stack.length; i++) {
            if (stack[i] == null || stack[i].isBlank()) {
                continue;
            }
            if (path.length() > 0) {
                path.append(" > ");
            }
            path.append(stack[i]);
        }
        return path.toString();
    }

    /**
     * 正文太长 → 拆成几片(相邻两片留重叠)。
     *
     * <p>⚠️ <b>拆开的两片之间要留重叠</b>:问句常落在两半之间,不留重叠就有一半概率检索不到。
     *
     * <p>⚠️ <b>关掉 Token 切分时,一节就是一整块</b>(不拆、不重叠):
     * 这是「不做 Token 切分」的对照组,留着它才能拿两组的检索结果比一比。
     */
    private List<String> splitBody(String body) {
        if (!tokenSplitEnabled) {
            String whole = body.strip();
            return whole.isEmpty() ? List.of() : List.of(whole);
        }

        // 框架的切分器:按 token 切、在标点处断开
        List<String> pieces = new ArrayList<>();
        for (Document piece : splitter.split(new Document(body))) {
            String text = piece.getText();
            if (text != null && !text.isBlank()) {
                pieces.add(text.strip());
            }
        }
        if (pieces.isEmpty()) {
            return List.of();
        }

        // ⚠️ <b>太碎的尾巴并回前一片</b>:同一节被拆开后多出来的那一小片确实是碎片,
        //    拼回去才对(框架默认会把太短的片直接丢掉 —— 丢内容比多一个碎块更糟)。
        //    只合并「同一节拆出来的」碎片,不合并「两个不同的节」:
        //    一节就是一个完整的问答,哪怕它只有一句话,单独成块才是对的。
        if (pieces.size() > 1 && pieces.get(pieces.size() - 1).length() < minChunkChars) {
            String last = pieces.remove(pieces.size() - 1);
            int prev = pieces.size() - 1;
            pieces.set(prev, pieces.get(prev) + "\n\n" + last);
        }

        // ⚠️ 重叠:把上一片的尾巴带给下一片
        if (overlapChars > 0) {
            for (int i = 1; i < pieces.size(); i++) {
                String tail = tailOf(pieces.get(i - 1), overlapChars);
                if (!tail.isEmpty()) {
                    pieces.set(i, tail + "\n" + pieces.get(i));
                }
            }
        }
        return pieces;
    }

    /** 取尾部若干字符做重叠 */
    private static String tailOf(String content, int chars) {
        if (content == null || chars <= 0 || content.length() <= chars) {
            return "";
        }
        return content.substring(content.length() - chars);
    }
}
