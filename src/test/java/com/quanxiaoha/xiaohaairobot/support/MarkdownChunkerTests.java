package com.quanxiaoha.xiaohaairobot.support;

import com.quanxiaoha.xiaohaairobot.config.CustomerServiceProperties;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * {@link MarkdownChunker} 的单元测试 —— 不连数据库、不调 embedding。
 *
 * <p>切块质量直接决定检索质量,这块的逻辑必须单独钉住:
 * 一个标题切一块、标题路径对不对、太长的节拆开时有没有重叠。
 */
class MarkdownChunkerTests {

    /** 造一个切块器 */
    private static MarkdownChunker chunker(int chunkChars, int overlapChars, int minChars) {
        CustomerServiceProperties properties = new CustomerServiceProperties();
        CustomerServiceProperties.Vectorize config = properties.getVectorize();
        config.setChunkChars(chunkChars);
        config.setChunkOverlapChars(overlapChars);
        config.setMinChunkChars(minChars);
        return new MarkdownChunker(properties);
    }

    /** 造一节很长的内容(会被拆成多片) */
    private static String longBody(int sentences) {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < sentences; i++) {
            sb.append("句子").append(i).append('。');
        }
        return sb.toString();
    }

    @Test
    @DisplayName("一个标题 = 一块 → 两节切出两块,标题路径带父级")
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

        List<MarkdownChunker.Chunk> chunks = chunker.chunk(markdown);
        assertEquals(2, chunks.size(), "两个二级标题应该切出两块(别贪心塞进一块)");

        assertEquals("常见问题 > 课程形式", chunks.get(0).heading(), "标题路径要带上父级");
        assertTrue(chunks.get(0).content().contains("实战专栏是视频讲解的吗？"), "块正文要含原内容");
        assertTrue(chunks.get(0).content().contains("课程形式"), "块正文要含标题路径");

        assertEquals("常见问题 > 退款政策", chunks.get(1).heading());
        assertTrue(chunks.get(1).content().contains("7 天内可以无理由退款"));
        // ⚠️ 两块的内容不该互相掺杂 —— 掺了就分不清哪个问答对应哪块
        assertFalse(chunks.get(0).content().contains("无理由退款"), "第一节不该混进第二节的内容");
    }

    @Test
    @DisplayName("块序号从 0 连续递增")
    void chunkIndexIsSequential() {
        MarkdownChunker chunker = chunker(200, 0, 0);
        String markdown = "## A\n\n内容一\n\n## B\n\n内容二\n\n## C\n\n内容三\n";
        List<MarkdownChunker.Chunk> chunks = chunker.chunk(markdown);
        for (int i = 0; i < chunks.size(); i++) {
            assertEquals(i, chunks.get(i).index(), "块序号要连续");
        }
    }

    @Test
    @DisplayName("一节太长被拆开 → 相邻两片有重叠(问句落在中间也检索得到)")
    void overlapIsApplied() {
        MarkdownChunker chunker = chunker(120, 40, 0);
        String markdown = "## 长章节\n\n" + longBody(40) + "\n";

        List<MarkdownChunker.Chunk> chunks = chunker.chunk(markdown);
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

        List<MarkdownChunker.Chunk> chunks = chunker.chunk(markdown);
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
        assertTrue(chunker.chunk(null).isEmpty());
        assertTrue(chunker.chunk("").isEmpty());
        assertTrue(chunker.chunk("   \n\n  ").isEmpty());
    }

    @Test
    @DisplayName("没有标题的纯文本 → 按长度切,不丢内容")
    void plainTextWithoutHeading() {
        MarkdownChunker chunker = chunker(100, 0, 0);
        String body = "这是第0句话。".repeat(30);
        List<MarkdownChunker.Chunk> chunks = chunker.chunk(body);
        assertFalse(chunks.isEmpty(), "纯文本也要切出块");
        assertTrue(chunks.get(0).content().contains("这是第0句话。"), "内容不能丢");
        assertTrue(chunks.get(chunks.size() - 1).content().contains("这是第0句话。"), "末尾内容不能丢");
    }

    @Test
    @DisplayName("token 估算 → 中文约 1 字 1 token,英文约 4 字符 1 token")
    void tokenEstimate() {
        assertEquals(0, MarkdownChunker.estimateTokens(""));
        assertEquals(11, MarkdownChunker.estimateTokens("十个中文字符测试一下啊"), "中文约 1 字 1 token");
        // 40 个 ASCII 字符 ≈ 10 token
        assertEquals(10, MarkdownChunker.estimateTokens("abcdefghijklmnopqrstuvwxyz0123456789ABCD"));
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
        //    标题正则就匹配不上,整篇文档被当成一整块(实测 4 块 → 1 块),检索质量直接崩
        String crlf = lf.replace("\n", "\r\n");

        List<MarkdownChunker.Chunk> fromLf = chunker.chunk(lf);
        List<MarkdownChunker.Chunk> fromCrlf = chunker.chunk(crlf);

        assertEquals(fromLf.size(), fromCrlf.size(), "CRLF 和 LF 必须切出同样多的块");
        assertEquals(2, fromCrlf.size(), "两个二级标题应该切出两块");
        assertEquals("常见问题 > 课程形式", fromCrlf.get(0).heading(),
                "CRLF 下标题路径也要认得出来");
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
        List<MarkdownChunker.Chunk> chunks = chunker.chunk(markdown);
        assertEquals(2, chunks.size(), "两个标题 = 两块,不能混成一块");
        assertTrue(chunks.get(1).content().contains("短。"), "第二节的内容单独成块");
        assertFalse(chunks.get(0).content().contains("短。"), "第一节不该混进第二节的内容");
    }

    @Test
    @DisplayName("一节拆开后多出来的碎片 → 并回前一片(同一节内部才合并)")
    void mergesTrailingFragmentOfSameSection() {
        // chunkChars=120:一节会被拆成多片;minChunkChars=50:最后一片太小就并回去
        MarkdownChunker chunker = chunker(120, 0, 50);
        StringBuilder body = new StringBuilder();
        for (int i = 0; i < 20; i++) {
            body.append("这是第").append(i).append("个很长的句子用来撑满长度。");
        }
        body.append("\n\n最后只剩一点点。");
        String markdown = "## 一个很长的章节\n\n" + body + "\n";

        List<MarkdownChunker.Chunk> chunks = chunker.chunk(markdown);
        assertTrue(chunks.size() >= 1);
        // 整篇都在同一节里 → 标题路径只有一个
        for (MarkdownChunker.Chunk chunk : chunks) {
            assertEquals("一个很长的章节", chunk.heading());
        }
    }
}
