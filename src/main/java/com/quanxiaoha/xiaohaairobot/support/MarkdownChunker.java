package com.quanxiaoha.xiaohaairobot.support;

import com.quanxiaoha.xiaohaairobot.config.CustomerServiceProperties;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Markdown 切块器 —— 把一篇问答文档切成若干块,每块拿去做一个向量。
 *
 * <p>⚠️ <b>切块质量直接决定检索质量</b>:块切得不好,再好的 embedding 也检索不出来。
 * 本切法的三个要点:
 * <ol>
 *   <li><b>一个标题 = 一块</b>:知识库问答天然是「一个标题 = 一个问答」的写法,
 *       按标题切出来的块语义最完整 —— 半截的问答最没法检索。
 *       ⚠️ 别贪心把好几节塞进一块:一�� 500 字的块里混着 10 个问答,
 *       它的向量跟哪个问题都不像,检索出来也没法用。</li>
 *   <li><b>只有「一节太长被拆开」时才做重叠</b>:问句常落在被拆开的两半之间
 *       (「那退款呢」正好接在上一段末尾),这时留一点重叠能明显提高召回。
 *       一节就是一块的时候不需要重叠 —— 它本来就是完整的。</li>
 *   <li><b>带上标题路径</b>(面包屑):块的内容是「常见问题 &gt; 退款政策」+ 正文,
 *       光看正文可能不知道在讲什么,而且父标题常常就是关键信息。</li>
 * </ol>
 *
 * <p>块太长(超过 {@code chunkChars})再按段落拆,段落还太长就按句子拆。
 */
@Component
public class MarkdownChunker {

    /** ATX 标题:{@code #} ~ {@code ######} + 空格 + 标题文字 */
    private static final Pattern HEADING = Pattern.compile("^(#{1,6})\\s+(.*)$");

    /** 句子边界(中英文标点都算)—— 用来把超长段落切成句子 */
    private static final Pattern SENTENCE = Pattern.compile("(?<=[。！？!?;；\\n])");

    /** 单块的最大字符数 */
    private final int chunkChars;

    /** 相邻块的重叠字符数 */
    private final int overlapChars;

    /** 小于这个字符数的块会被并到下一块(避免碎块) */
    private final int minChunkChars;

    /**
     * ⚠️ 收<b>整个</b> {@link CustomerServiceProperties},不要只收 {@code Vectorize}:
     * {@code Vectorize} 是配置类的嵌套类,Spring 不会把它单独注册成 bean
     * (启动会报 "Consider defining a bean of type 'CustomerServiceProperties$Vectorize'")。
     *
     * @param properties 智能客服的配置
     */
    public MarkdownChunker(CustomerServiceProperties properties) {
        CustomerServiceProperties.Vectorize config = properties.getVectorize();
        this.chunkChars = Math.max(100, config.getChunkChars());
        this.overlapChars = Math.max(0, config.getChunkOverlapChars());
        this.minChunkChars = Math.max(0, config.getMinChunkChars());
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
     * 切块。
     *
     * @param markdown 原文
     * @return 块列表(顺序 = 原文顺序);原文为空返回空列表
     */
    public List<Chunk> chunk(String markdown) {
        List<Chunk> chunks = new ArrayList<>();
        if (markdown == null || markdown.isBlank()) {
            return chunks;
        }

        // ⚠️ <b>先统一换行符</b>:Windows 上编辑/保存的 .md 是 CRLF,
        //    不归一化的话每行尾巴上都带着 \r,标题正则的 $ 匹配不上 ——
        //    结果整篇文档被当成一整块(实测:4 个问答的文档只切出 1 块),
        //    检索质量直接崩:一个混合了 4 个问答的向量,跟哪个问题都不像。
        //    这个坑很隐蔽:同一份内容存成 LF 就正常、存成 CRLF 就坏。
        String text = normalizeNewlines(markdown);

        // ── 1. 按标题切成「小节」(正文不含标题行,标题路径单独记) ──
        List<Section> sections = splitSections(text);

        // ── 2. 太长的节拆开(拆开的部分之间有重叠);拆出来的最后一片太小就并回前一片 ──
        List<Section> pieces = new ArrayList<>();
        for (Section section : sections) {
            List<Section> parts = splitLongSection(section);
            // ⚠️ <b>只合并「同一节拆出来的」碎片</b>,不合并「两个不同的节」:
            //    一节就是一个完整的问答,哪怕它只有一句话,单独成块才是对的 ——
            //    把两个问答混进一块,它的向量跟哪个问题都不像,检索出来没法用。
            //    而一节被拆开后多出来的那一小片确实是碎片,拼回去才对。
            if (parts.size() > 1 && parts.get(parts.size() - 1).body().length() < minChunkChars) {
                Section last = parts.remove(parts.size() - 1);
                Section prev = parts.get(parts.size() - 1);
                parts.set(parts.size() - 1, new Section(prev.heading(), prev.body() + "\n\n" + last.body()));
            }
            pieces.addAll(parts);
        }

        // ── 3. 拼成最终的块 ─────────────────────────────────────
        for (Section piece : pieces) {
            String body = piece.body().strip();
            if (body.isEmpty()) {
                continue;
            }
            // 标题路径 + 正文:检索时这段文本整体参与向量化,块才带得上上下文
            String content = piece.heading().isEmpty() ? body : piece.heading() + "\n" + body;
            chunks.add(new Chunk(chunks.size(), piece.heading(), content, estimateTokens(content)));
        }
        return chunks;
    }

    /**
     * 把 CRLF / 裸 CR 都归一成 LF。
     *
     * <p>⚠️ <b>必须做</b>:Windows 上存的 .md 是 CRLF,而标题正则按行尾匹配 ——
     * 行尾多一个 {@code \r} 就匹配不上,整篇文档会被当成一整块。
     */
    private static String normalizeNewlines(String text) {
        return text.replace("\r\n", "\n").replace('\r', '\n');
    }

    /**
     * 按标题切成小节。
     *
     * <p>标题栈维护「标题路径」:遇到 {@code ##} 时,上一层的 {@code #} 标题就是它的父级。
     *
     * <p>⚠️ <b>标题行不进正文</b> —— 它已经变成面包屑路径了,再放一遍是重复。
     */
    private List<Section> splitSections(String markdown) {
        List<Section> sections = new ArrayList<>();
        String[] lines = markdown.split("\n", -1);

        // 标题栈:level → 标题文字
        String[] stack = new String[7];
        List<String> body = new ArrayList<>();

        for (String line : lines) {
            Matcher m = HEADING.matcher(line);
            if (m.matches()) {
                // 先把攒到这儿的内容收成一节
                addSection(sections, headingPath(stack), body);
                body.clear();
                int level = m.group(1).length();
                stack[level] = m.group(2).strip();
                // 更深的层级清掉(换个分支了)
                for (int i = level + 1; i < stack.length; i++) {
                    stack[i] = null;
                }
            } else {
                body.add(line);
            }
        }
        addSection(sections, headingPath(stack), body);
        return sections;
    }

    /**
     * 收一节 —— <b>正文全空白的不要</b>。
     *
     * <p>⚠️ 文档开头常常只有一个「# 总标题」,还没内容就被下一个标题切走了 ——
     * 那一段正文是空的,收进来会变成一个空壳小节,后面还得跟真正的内容合并,
     * 合并时又容易把标题路径搞错。直接不收最省事。
     */
    private static void addSection(List<Section> sections, String heading, List<String> body) {
        if (body.isEmpty()) {
            return;
        }
        String text = String.join("\n", body).strip();
        if (text.isEmpty()) {
            return;
        }
        sections.add(new Section(heading, text));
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
     * 小节太长 → 按段落拆;段落还太长 → 按句子拆。
     *
     * <p>⚠️ <b>拆开的部分之间留重叠</b>:问句常落在两半之间,不留重叠就有一半概率检索不到。
     */
    private List<Section> splitLongSection(Section section) {
        List<Section> result = new ArrayList<>();
        if (section.body().length() <= chunkChars) {
            result.add(section);
            return result;
        }

        // 按空行分段落,逐段累加
        String[] paragraphs = section.body().split("\n\\s*\n");
        StringBuilder buffer = new StringBuilder();
        for (String paragraph : paragraphs) {
            String p = paragraph.strip();
            if (p.isEmpty()) {
                continue;
            }
            if (buffer.length() > 0 && buffer.length() + p.length() > chunkChars) {
                result.addAll(splitBySentence(section.heading(), buffer.toString()));
                buffer.setLength(0);
            }
            if (buffer.length() > 0) {
                buffer.append("\n\n");
            }
            buffer.append(p);
        }
        if (buffer.length() > 0) {
            result.addAll(splitBySentence(section.heading(), buffer.toString()));
        }
        return result;
    }

    /**
     * 还是太长 → 按句子切(句子边界:中英文句末标点)。
     *
     * <p>⚠️ 切出来的相邻两片之间<b>带重叠</b>(上一片的尾巴带进下一片)。
     */
    private List<Section> splitBySentence(String heading, String text) {
        List<Section> result = new ArrayList<>();
        if (text.length() <= chunkChars) {
            result.add(new Section(heading, text));
            return result;
        }
        StringBuilder buffer = new StringBuilder();
        for (String sentence : SENTENCE.split(text)) {
            String s = sentence.strip();
            if (s.isEmpty()) {
                continue;
            }
            if (buffer.length() > 0 && buffer.length() + s.length() > chunkChars) {
                result.add(new Section(heading, buffer.toString()));
                // ⚠️ 重叠:把刚收完这块的尾巴留给下一块
                buffer = new StringBuilder(overlapTail(buffer.toString()));
            }
            if (buffer.length() > 0) {
                buffer.append(' ');
            }
            buffer.append(s);
        }
        if (buffer.length() > 0) {
            result.add(new Section(heading, buffer.toString()));
        }
        return result;
    }

    /** 取尾部若干字符做重叠 */
    private String overlapTail(String content) {
        if (overlapChars <= 0 || content.length() <= overlapChars) {
            return "";
        }
        return content.substring(content.length() - overlapChars);
    }

    /**
     * 估算 token 数。
     *
     * <p>⚠️ <b>是估算</b>:中文大约 1 字 1 token,英文大约 4 字符 1 token。
     * 真实值要等 embedding 接口返回 total_tokens,但那是<b>整批</b>的,摊到每块上反而不准。
     * 这个列只用于统计,差个百分之几没关系。
     */
    public static int estimateTokens(String text) {
        if (text == null || text.isEmpty()) {
            return 0;
        }
        int cjk = 0;
        int other = 0;
        for (int i = 0; i < text.length(); i++) {
            char c = text.charAt(i);
            if ((c >= 0x4E00 && c <= 0x9FFF) || (c >= 0x3000 && c <= 0x303F) || (c >= 0xFF00 && c <= 0xFFEF)) {
                cjk++;
            } else {
                other++;
            }
        }
        return cjk + (other + 3) / 4;
    }

    /**
     * 一小节(标题路径 + 正文)。
     *
     * @param heading 标题路径(面包屑)
     * @param body    正文
     */
    private record Section(String heading, String body) {
    }
}
