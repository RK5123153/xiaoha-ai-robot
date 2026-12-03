package com.quanxiaoha.xiaohaairobot.service;

import com.fasterxml.jackson.databind.JsonNode;
import com.quanxiaoha.xiaohaairobot.config.CustomerServiceProperties;
import com.quanxiaoha.xiaohaairobot.support.JsonSupport;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.ai.document.Document;

import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * {@link RerankServiceImpl} 的单元测试 —— <b>不烧 token</b>。
 *
 * <p>厂商接口是<b>按 token 计费</b>的,所以这里不起 Spring 上下文、不连真接口,
 * 改用 JDK 自带的 {@link HttpServer} 起一个本地假接口:
 * 请求体原样记下来(好断言「送出去的是什么」),响应由测试自己摆。
 *
 * <p><b>重点验这几件事</b>:
 * <ul>
 *   <li><b>请求体里的中文必须转义成 {@code \\uXXXX}</b> —— 百炼网关直接拒收裸 UTF-8 的请求体
 *       (报的还是「Required body invalid」,看不出是编码问题),这个坑必须有测试守着;</li>
 *   <li>开关关掉 / 候选只有一条 → <b>一次接口都不调</b>;</li>
 *   <li>接口报错 → <b>退回融合顺序</b>,不抛异常(检索链路不能被精排拖垮);</li>
 *   <li>同样的问题 + 同样的候选 → <b>命中缓存,不再调接口</b>(省钱);</li>
 *   <li>候选池有上限、池子外面的块<b>不丢</b>。</li>
 * </ul>
 */
class RerankServiceTests {

    /** 本地假接口 */
    private static HttpServer server;

    /** 假接口收到的请求体(每次一条) */
    private static final List<String> requestBodies = new ArrayList<>();

    /** 假接口这轮返回什么 */
    private static volatile String responseBody = "";

    /** 假接口这轮返回的 HTTP 状态码 */
    private static volatile int responseCode = 200;

    @BeforeAll
    static void startServer() throws IOException {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/rerank", exchange -> {
            requestBodies.add(new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
            byte[] out = responseBody.getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "application/json");
            exchange.sendResponseHeaders(responseCode, out.length);
            try (OutputStream os = exchange.getResponseBody()) {
                os.write(out);
            }
        });
        server.start();
    }

    @AfterAll
    static void stopServer() {
        if (server != null) {
            server.stop(0);
        }
    }

    @AfterEach
    void reset() {
        requestBodies.clear();
        responseCode = 200;
        responseBody = "";
    }

    // ────────────────────────────── 工具 ──────────────────────────────

    /** 造一份配置(重排开着,地址指向本地假接口) */
    private CustomerServiceProperties properties() {
        CustomerServiceProperties properties = new CustomerServiceProperties();
        properties.getRerank().setEnabled(true);
        properties.getRerank().setApiKey("test-key");
        properties.getRerank().setApiUrl("http://127.0.0.1:" + server.getAddress().getPort() + "/rerank");
        properties.getRerank().setCandidateLimit(6);
        properties.getRerank().setMaxDocChars(300);
        return properties;
    }

    /** 造一个块 */
    private Document document(String id, String text) {
        return Document.builder().id(id).text(text).build();
    }

    /** 造三个候选 */
    private List<Document> candidates() {
        return List.of(
                document("d1", "退款政策:7 天内可无理由退款。"),
                document("d2", "加入方式:微信扫码即可加入星球。"),
                document("d3", "价格:星球年费 89 元。"));
    }

    /** 假接口返回:index 2 最相关,其次 index 0,最后 index 1 */
    private void respondOrder(int... indexes) {
        StringBuilder sb = new StringBuilder("{\"output\":{\"results\":[");
        for (int i = 0; i < indexes.length; i++) {
            if (i > 0) {
                sb.append(',');
            }
            sb.append("{\"index\":").append(indexes[i])
                    .append(",\"relevance_score\":").append(String.format("%.4f", 0.9D - i * 0.2D)).append('}');
        }
        sb.append("]},\"usage\":{\"total_tokens\":42}}");
        responseBody = sb.toString();
    }

    // ────────────────────────────── 用例 ──────────────────────────────

    @Test
    @DisplayName("开关关掉 → 顺序一个字都不改,接口一次都不调")
    void disabledKeepsOrderAndSkipsCall() {
        CustomerServiceProperties properties = properties();
        properties.getRerank().setEnabled(false);
        RerankServiceImpl service = new RerankServiceImpl(properties);

        List<Document> result = service.rerank("加入星球", candidates());

        assertEquals(List.of("d1", "d2", "d3"), result.stream().map(Document::getId).toList(),
                "开关关掉就该原样返回");
        assertEquals(0, requestBodies.size(), "开关关掉时不该调接口");
    }

    @Test
    @DisplayName("重排 → 按分数重排,并把分数写进元数据")
    void rerankReordersByScore() {
        respondOrder(2, 0, 1);
        RerankServiceImpl service = new RerankServiceImpl(properties());

        List<Document> result = service.rerank("加入星球", candidates());

        assertEquals(List.of("d3", "d1", "d2"), result.stream().map(Document::getId).toList(),
                "要按接口给的相关性分数重排");
        Object score = result.get(0).getMetadata().get(RerankServiceImpl.SCORE_METADATA_KEY);
        assertNotNull(score, "重排得分要写进元数据(前端展示来源时能看到)");
        assertEquals(0.9D, ((Number) score).doubleValue(), 0.0001D);
        assertEquals(1, requestBodies.size(), "该调一次接口");
    }

    @Test
    @DisplayName("请求体里的中文要转义成 \\uXXXX(百炼网关拒收裸 UTF-8)")
    void chineseIsEscapedInRequestBody() {
        respondOrder(0, 1, 2);
        RerankServiceImpl service = new RerankServiceImpl(properties());

        service.rerank("加入星球能享受哪些服务", candidates());

        String body = requestBodies.get(0);
        assertTrue(body.chars().allMatch(c -> c < 128),
                "请求体必须是纯 ASCII(中文转成 \\uXXXX),否则网关拒收,实际: " + body);
        assertTrue(body.contains("\\u"), "中文应该被转义成 \\uXXXX,实际: " + body);
        // 转义之后,解析回来还是那句话(没转义错)
        JsonNode parsed = JsonSupport.readTree(body);
        assertEquals("加入星球能享受哪些服务", parsed.path("input").path("query").asText());
    }

    @Test
    @DisplayName("候选只有一条 → 不调接口(排了也是它自己第一)")
    void singleCandidateSkipsCall() {
        RerankServiceImpl service = new RerankServiceImpl(properties());

        List<Document> result = service.rerank("加入星球", List.of(document("d1", "只有一条")));

        assertEquals(1, result.size());
        assertEquals(0, requestBodies.size(), "一条候选不用排");
    }

    @Test
    @DisplayName("接口报错 → 退回融合顺序,不抛异常(检索链路不能被精排拖垮)")
    void serverErrorFallsBackToOriginalOrder() {
        responseCode = 500;
        responseBody = "{\"code\":\"InternalError\",\"message\":\"boom\"}";
        RerankServiceImpl service = new RerankServiceImpl(properties());

        List<Document> result = service.rerank("加入星球", candidates());

        assertEquals(List.of("d1", "d2", "d3"), result.stream().map(Document::getId).toList(),
                "接口挂了应该退回融合顺序");
    }

    @Test
    @DisplayName("接口返回的下标越界 → 那条丢掉,其余照常")
    void outOfRangeIndexIsDropped() {
        respondOrder(5, 1);
        RerankServiceImpl service = new RerankServiceImpl(properties());

        List<Document> result = service.rerank("加入星球", candidates());

        assertEquals(List.of("d2", "d1", "d3"), result.stream().map(Document::getId).toList(),
                "越界的下标要丢掉,没被点名的块按原顺序补在后面");
    }

    @Test
    @DisplayName("同样的问题 + 同样的候选 → 命中缓存,不再调接口(省钱)")
    void cacheAvoidsSecondCall() {
        respondOrder(2, 0, 1);
        RerankServiceImpl service = new RerankServiceImpl(properties());

        List<Document> first = service.rerank("加入星球", candidates());
        List<Document> second = service.rerank("加入星球", candidates());

        assertEquals(1, requestBodies.size(), "第二次该命中缓存,不该再调接口");
        assertEquals(first.stream().map(Document::getId).toList(),
                second.stream().map(Document::getId).toList(), "缓存命中后顺序要一样");
    }

    @Test
    @DisplayName("换了问题 → 缓存不命中(重新调一次)")
    void differentQuestionMissesCache() {
        respondOrder(2, 0, 1);
        RerankServiceImpl service = new RerankServiceImpl(properties());

        service.rerank("加入星球", candidates());
        service.rerank("星球多少钱", candidates());

        assertEquals(2, requestBodies.size(), "换了问题就该重新调");
    }

    @Test
    @DisplayName("候选池有上限,但池子外面的块不能丢")
    void candidatePoolIsCappedButNothingIsLost() {
        respondOrder(0, 1, 2);
        CustomerServiceProperties properties = properties();
        properties.getRerank().setCandidateLimit(3);
        RerankServiceImpl service = new RerankServiceImpl(properties);

        List<Document> many = new ArrayList<>();
        for (int i = 1; i <= 6; i++) {
            many.add(document("d" + i, "候选 " + i));
        }
        List<Document> result = service.rerank("加入星球", many);

        JsonNode sent = JsonSupport.readTree(requestBodies.get(0)).path("input").path("documents");
        assertEquals(3, sent.size(), "送进重排的候选条数要受 candidate-limit 限制");
        assertEquals(6, result.size(), "池子外面的块也得留着(少一条知识都不能少)");
        assertEquals(List.of("d1", "d2", "d3"),
                result.stream().map(Document::getId).toList().subList(0, 3),
                "重排后的前三条在最前面");
    }

    @Test
    @DisplayName("正文太长 → 截断(不然会顶穿厂商的输入上限)")
    void longDocumentIsTruncated() {
        respondOrder(0, 1);
        CustomerServiceProperties properties = properties();
        properties.getRerank().setMaxDocChars(20);
        RerankServiceImpl service = new RerankServiceImpl(properties);

        // ⚠️ 至少两块:只有一块的时候根本不会调接口(排了也是它自己第一)
        service.rerank("加入星球", List.of(
                document("d1", "一".repeat(500)),
                document("d2", "短的一块")));

        JsonNode sent = JsonSupport.readTree(requestBodies.get(0)).path("input").path("documents");
        assertEquals(2, sent.size(), "两块都该送出去");
        assertEquals(20, sent.get(0).asText().length(), "正文要截断到配置的字符数");
        assertEquals(4, sent.get(1).asText().length(), "没超长的正文不动");
    }

    @Test
    @DisplayName("没配 key → 跳过重排,不调接口(不拿空 key 去撞厂商的墙)")
    void missingKeySkipsCall() {
        CustomerServiceProperties properties = properties();
        properties.getRerank().setApiKey("");
        RerankServiceImpl service = new RerankServiceImpl(properties);

        List<Document> result = service.rerank("加入星球", candidates());

        assertEquals(3, result.size());
        assertEquals(0, requestBodies.size(), "没 key 不该调接口");
        assertFalse(result.isEmpty());
    }
}
