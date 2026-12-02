package com.quanxiaoha.xiaohaairobot.support;

import com.quanxiaoha.xiaohaairobot.config.CustomerServiceProperties;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 「解析 + 切块」的单元测试 —— 不连数据库、不调 embedding。
 *
 * <p>切块质量直接决定检索质量,这块的逻辑必须单独钉住:
 * 一个标题切一块、标题路径对不对、太长的节拆开时有没有重叠。
 *
 * <p>⚠️ 解析用的是 Spring AI 的 {@code MarkdownDocumentReader}(commonmark),
 * 所以这里连着 reader 一起测 —— 切块器吃的就是它的小节。
 */
class MarkdownChunkerTests {

    /** 造一个切块器 */
    private static MarkdownChunker chunker(int chunkTokens, int overlapChars, int minChars) {
        CustomerServiceProperties properties = new CustomerServiceProperties();
        CustomerServiceProperties.Vectorize config = properties.getVectorize();
        config.setChunkTokens(chunkTokens);
        config.setChunkOverlapChars(overlapChars);
        config.setMinChunkChars(minChars);
        return new MarkdownChunker(properties);
    }

    /** 造一个切块器(能指定「标点截断的最小字符数」) */
    private static MarkdownChunker chunker(int chunkTokens, int overlapChars, int minChars, int minChunkSizeChars) {
        CustomerServiceProperties properties = new CustomerServiceProperties();
        CustomerServiceProperties.Vectorize config = properties.getVectorize();
        config.setChunkTokens(chunkTokens);
        config.setChunkOverlapChars(overlapChars);
        config.setMinChunkChars(minChars);
        config.setMinChunkSizeChars(minChunkSizeChars);
        return new MarkdownChunker(properties);
    }

    /** 解析 + 切块(真实链路:reader → chunker) */
    private static List<MarkdownChunker.Chunk> chunk(MarkdownChunker chunker, String markdown) {
        return chunker.chunk(new MarkdownReader().loadMarkdown(markdown, Map.of()));
    }

    /** 造一节很长的内容(会被拆成多片) */
    private static String longBody(int sentences) {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < sentences; i++) {
            sb.append("句子").append(i).append('。');
        }
        return sb.toString();
    }

    /**
     * 造一节<b>长短不一的</b>内容。
     *
     * <p>⚠️ <b>为什么要长短不一</b>:句子等长时,块的硬边界(按 token 数切)有可能刚好落在
     * 句号后面 —— 那时块尾本来就是「。」,断言「块尾落在标点上」就<b>恒真</b>,
     * 测不出「标点截断到底有没有生效」。句子长短交错,边界落在句子中间的概率就高得多。
     */
    private static String longBodyVarying(int sentences) {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < sentences; i++) {
            sb.append("第").append(i).append("个知识点讲了");
            sb.append("细节".repeat(i % 7 + 1));
            sb.append('。');
        }
        return sb.toString();
    }

    @Test
    @DisplayName("一个标题 = 一块 → 两节切出两块,块正文带上面包屑")
    void splitsByHeading() {
        MarkdownChunker chunker = chunker(500, 0, 0);
        String markdown = """
                # 常见问题

                ## 课程形式

                实战专栏是视频讲解的吗？

                是的，全部视频讲解。

                ## 退款政策

                购买后 7 天内可以无理由退款。
                """;

        List<MarkdownChunker.Chunk> chunks = chunk(chunker, markdown);
        assertEquals(2, chunks.size(), "两个二级标题应该切出两块(别贪心塞进一块)");

        assertTrue(chunks.get(0).heading().contains("课程形式"), "块要带上面包屑,实际 " + chunks.get(0).heading());
        assertTrue(chunks.get(0).content().contains("实战专栏是视频讲解的吗？"), "块正文要含原内容");
        assertTrue(chunks.get(0).content().contains("课程形式"), "块正文要含标题路径");

        assertTrue(chunks.get(1).heading().contains("退款政策"), "块要带上面包屑");
        assertTrue(chunks.get(1).content().contains("7 天内可以无理由退款"));
        // ⚠️ 两块的内容不该互相掺杂 —— 掺了就分不清哪个问答对应哪块
        assertFalse(chunks.get(0).content().contains("无理由退款"), "第一节不该混进第二节的内容");
    }

    @Test
    @DisplayName("块序号从 0 连续递增")
    void chunkIndexIsSequential() {
        MarkdownChunker chunker = chunker(200, 0, 0);
        String markdown = "## A\n\n内容一\n\n## B\n\n内容二\n\n## C\n\n内容三\n";
        List<MarkdownChunker.Chunk> chunks = chunk(chunker, markdown);
        for (int i = 0; i < chunks.size(); i++) {
            assertEquals(i, chunks.get(i).index(), "块序号要连续");
        }
    }

    @Test
    @DisplayName("一节太长被拆开 → 相邻两片有重叠(问句落在中间也检索得到)")
    void overlapIsApplied() {
        MarkdownChunker chunker = chunker(120, 40, 0);
        String markdown = "## 长章节\n\n" + longBody(40) + "\n";

        List<MarkdownChunker.Chunk> chunks = chunk(chunker, markdown);
        assertTrue(chunks.size() >= 2, "内容够长,应该被拆成多片");

        String prev = chunks.get(0).content();
        String cur = chunks.get(1).content();
        String tail = prev.substring(Math.max(0, prev.length() - 30));
        assertTrue(cur.contains(tail), "上一片的尾巴应该出现在下一片里(重叠生效了)");
    }

    @Test
    @DisplayName("overlap=0 → 拆开的两片之间没有重复")
    void noOverlapWhenDisabled() {
        MarkdownChunker chunker = chunker(120, 0, 0);
        String markdown = "## 长章节\n\n" + longBody(40) + "\n";

        List<MarkdownChunker.Chunk> chunks = chunk(chunker, markdown);
        assertTrue(chunks.size() >= 2);
        String prev = chunks.get(0).content();
        String cur = chunks.get(1).content();
        String tail = prev.substring(Math.max(0, prev.length() - 30));
        assertFalse(cur.contains(tail), "overlap=0 时不该有重复");
    }

    @Test
    @DisplayName("空内容 / 纯空白 → 返回空列表")
    void emptyInput() {
        MarkdownChunker chunker = chunker(500, 80, 50);
        assertTrue(chunk(chunker, null).isEmpty());
        assertTrue(chunk(chunker, "").isEmpty());
        assertTrue(chunk(chunker, "   \n\n  ").isEmpty());
    }

    @Test
    @DisplayName("没有标题的纯文本 → 按长度切,不丢内容")
    void plainTextWithoutHeading() {
        MarkdownChunker chunker = chunker(100, 0, 0);
        String body = "这是第0句话。".repeat(30);
        List<MarkdownChunker.Chunk> chunks = chunk(chunker, body);
        assertFalse(chunks.isEmpty(), "纯文本也要切出块");
        assertTrue(chunks.get(0).content().contains("这是第0句话。"), "内容不能丢");
        assertTrue(chunks.get(chunks.size() - 1).content().contains("这是第0句话。"), "末尾内容不能丢");
    }

    @Test
    @DisplayName("CRLF 换行(Windows 存的 .md)→ 切块结果必须和 LF 一样")
    void crlfLineEndings() {
        MarkdownChunker chunker = chunker(500, 0, 0);
        String lf = """
                # 常见问题

                ## 课程形式

                实战专栏是视频讲解的吗？

                ## 退款政策

                购买后 7 天内可以无理由退款。
                """;
        // ⚠️ Windows 上编辑/保存的 .md 就是 CRLF —— 行尾多一个 \r,
        //    标题正则就匹配不上,整篇文档会被当成一整块(实测 4 块 → 1 块),检索质量直接崩
        String crlf = lf.replace("\n", "\r\n");

        List<MarkdownChunker.Chunk> fromLf = chunk(chunker, lf);
        List<MarkdownChunker.Chunk> fromCrlf = chunk(chunker, crlf);

        assertEquals(fromLf.size(), fromCrlf.size(), "CRLF 和 LF 必须切出同样多的块");
        assertEquals(2, fromCrlf.size(), "两个二级标题应该切出两块");
        // 块正文里不该残留 \r —— 它会进向量,变成噪音
        for (MarkdownChunker.Chunk chunk : fromCrlf) {
            assertFalse(chunk.content().contains("\r"), "块正文里不该有 \\r");
        }
    }

    @Test
    @DisplayName("短的一节 → 照样单独成块(一节 = 一个完整问答,不能跟别的节混)")
    void shortSectionStaysItsOwnChunk() {
        MarkdownChunker chunker = chunker(200, 0, 50);
        String markdown = "## 第一节\n\n" + "内容".repeat(60) + "\n\n## 第二节\n\n短。\n";
        List<MarkdownChunker.Chunk> chunks = chunk(chunker, markdown);
        assertEquals(2, chunks.size(), "两个标题 = 两块,不能混成一块");
        assertTrue(chunks.get(1).content().contains("短。"), "第二节的内容单独成块");
        assertFalse(chunks.get(0).content().contains("短。"), "第一节不该混进第二节的内容");
    }

    @Test
    @DisplayName("没有标题、只有 --- 分隔的问答文档 → 按分隔线切成多块")
    void splitsByThematicBreak() {
        // ⚠️ 这种写法(拿 --- 分隔一问一答、整篇没有标题)在知识库里很常见。
        //    不切的话整篇变成一块 —— 一块里混着十几个问答,它的向量跟哪个问题都不像,
        //    检索出来没法用。
        MarkdownChunker chunker = chunker(500, 0, 0);
        String markdown = """
                问题一:怎么退款?

                购买后 7 天内可以无理由退款。

                ---

                问题二:支持发票吗?

                支持电子发票,当场开具。
                """;

        List<MarkdownChunker.Chunk> chunks = chunk(chunker, markdown);
        assertEquals(2, chunks.size(), "两个 --- 分隔的问答应该切成两块");
        assertTrue(chunks.get(0).content().contains("怎么退款"));
        assertTrue(chunks.get(1).content().contains("支持发票"));
        assertFalse(chunks.get(0).content().contains("支持发票"), "两块不该互相掺杂");
    }

    @Test
    @DisplayName("标点截断的阈值跟着块大小走 → 块比框架默认的 350 字符还短时,块尾也落在标点上")
    void punctuationThresholdFollowsChunkSize() {
        // ⚠️ 框架的默认阈值是 350 **字符**,而块的大小是按 **token** 算的 —— 单位对不上。
        //    块只有 120 token(中文约 120~180 字符)时,「最后一个标点的位置 > 350」
        //    永远不成立,框架根本不会在标点处断,只能按 token 的硬边界切 ——
        //    「Vite 4、Ant Design Vue、Tailwindcss…」这种清单就被拦腰截断了。
        //    阈值跟着块大小走(折半)之后,标点截断才是活的。
        MarkdownChunker chunker = chunker(120, 0, 0);
        String markdown = "## 长章节\n\n" + longBodyVarying(40) + "\n";

        List<MarkdownChunker.Chunk> chunks = chunk(chunker, markdown);
        assertTrue(chunks.size() >= 2, "内容够长,应该被拆成多片");

        // 每一块(最后一块除外 —— 尾巴是原文的结尾,不一定落在标点上)都该断在句号上
        for (int i = 0; i < chunks.size() - 1; i++) {
            String content = chunks.get(i).content();
            String tail = content.substring(Math.max(0, content.length() - 10));
            assertTrue(content.endsWith("。"),
                    "第 " + i + " 块应该断在句号上,实际结尾是:" + tail);
        }
    }

    @Test
    @DisplayName("标点阈值配得比半个块还大 → 被夹住(不然标点截断直接失效,而且不报错)")
    void oversizedPunctuationThresholdIsClamped() {
        // ⚠️ 配一个比块还大的阈值 = 标点截断静默失效(切出来的块全是硬切出来的半截)。
        //    静默失效最难查,所以代码里把它夹住 —— 夹完的效果是「照旧在标点处断」。
        MarkdownChunker chunker = chunker(120, 0, 0, 350);
        String markdown = "## 长章节\n\n" + longBodyVarying(40) + "\n";

        List<MarkdownChunker.Chunk> chunks = chunk(chunker, markdown);
        assertTrue(chunks.size() >= 2, "内容够长,应该被拆成多片");

        for (int i = 0; i < chunks.size() - 1; i++) {
            String content = chunks.get(i).content();
            String tail = content.substring(Math.max(0, content.length() - 10));
            assertTrue(content.endsWith("。"),
                    "第 " + i + " 块应该断在句号上,实际结尾是:" + tail);
        }
    }

    @Test
    @DisplayName("关掉 Token 切分 → 一节 = 一块(「不切分」的对照组)")
    void tokenSplitDisabledKeepsSectionWhole() {
        // ⚠️ 关掉切分是留着做对比的:「一节里混着好几个话题」时,一块的向量跟哪个话题都不像。
        //    有了这个开关,「切 / 不切」两组的检索结果才能拿来比一比 ——
        //    而不是凭感觉觉得「切了总比不切强」(教程实测:块切得太碎反而更差)。
        CustomerServiceProperties properties = new CustomerServiceProperties();
        properties.getVectorize().setTokenSplitEnabled(false);
        MarkdownChunker chunker = new MarkdownChunker(properties);

        String markdown = "## 长章节\n\n" + longBody(40) + "\n";
        List<MarkdownChunker.Chunk> chunks = chunk(chunker, markdown);

        assertEquals(1, chunks.size(), "关掉切分后,一整节就是一块");
        assertTrue(chunks.get(0).content().contains("句子39。"), "内容不能丢");
    }

    @Test
    @DisplayName("YAML front matter → 剥掉,它是元信息不是知识")
    void stripsFrontMatter() {
        MarkdownChunker chunker = chunker(500, 0, 0);
        String markdown = """
                ---
                title: 常见问题
                tags:
                  - 退款
                ---

                ## 退款政策

                7 天内可无理由退款。
                """;

        List<MarkdownChunker.Chunk> chunks = chunk(chunker, markdown);
        assertEquals(1, chunks.size());
        assertFalse(chunks.get(0).content().contains("title:"), "front matter 不该进块正文");
        assertFalse(chunks.get(0).content().contains("tags:"), "front matter 不该进块正文");
        assertTrue(chunks.get(0).content().contains("退款政策"), "正文不能丢");
    }

    @Test
    @DisplayName("代码块里的 # 注释 → 不是标题,不该把文档切碎")
    void ignoresHeadingsInsideCodeFence() {
        // ⚠️ Shell / YAML / Python 的注释都以 # 开头,当标题处理会把文档拦腰截断
        MarkdownChunker chunker = chunker(500, 0, 0);
        String markdown = """
                ## 安装

                先装依赖:

                ```bash
                # 这是注释,不是标题
                npm install
                ```

                然后启动。
                """;

        List<MarkdownChunker.Chunk> chunks = chunk(chunker, markdown);
        assertTrue(chunks.size() >= 1, "代码块里的 # 不该被当成标题(否则整篇被切碎)");
        assertTrue(chunks.get(0).heading().contains("安装"), "标题路径要认得出");
        assertTrue(chunks.get(0).content().contains("# 这是注释"), "代码块内容要保留");
    }

    @Test
    @DisplayName("小节里有行内代码 → 标题(面包屑)不能丢)")
    void keepsHeadingWhenInlineCodeClobbersCategory() {
        // ⚠️ 官方 Reader 的 visit(Code) 会把小节的 category 改成 code_inline,
        //    把「这一节属于哪个标题」冲掉了 —— 标题一丢,块就少了上下文,
        //    检索时更容易被别的块挤掉(实测:FAQ 里带二维码的那一节就这么查不到)。
        MarkdownChunker chunker = chunker(500, 0, 0);
        String markdown = """
                ## 如何加入星球呢？

                微信扫描下面的优惠券就能加入：`扫码加入`
                """;

        List<MarkdownChunker.Chunk> chunks = chunk(chunker, markdown);
        assertEquals(1, chunks.size());
        assertTrue(chunks.get(0).heading().contains("如何加入星球呢"),
                "行内代码不该把标题挤掉,实际面包屑: " + chunks.get(0).heading());
        assertTrue(chunks.get(0).content().contains("如何加入星球呢"),
                "块正文里要带上面包屑,实际: " + chunks.get(0).content());
    }

    @Test
    @DisplayName("setext 标题(文字 + 下面的 --- / ===)→ 也算标题")
    void supportsSetextHeading() {
        MarkdownChunker chunker = chunker(500, 0, 0);
        String markdown = """
                退款政策
                ========

                7 天内可无理由退款。

                发票说明
                ========

                支持电子发票。
                """;

        List<MarkdownChunker.Chunk> chunks = chunk(chunker, markdown);
        assertEquals(2, chunks.size(), "两个 setext 标题应该切出两块");
        assertTrue(chunks.get(0).heading().contains("退款政策"), "块要带上面包屑");
        assertTrue(chunks.get(1).heading().contains("发票说明"), "块要带上面包屑");
        assertFalse(chunks.get(0).content().contains("支持电子发票"), "两块不该互相掺杂");
    }
}
