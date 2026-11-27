package com.quanxiaoha.xiaohaairobot.support;

import com.fasterxml.jackson.databind.JsonNode;
import com.quanxiaoha.xiaohaairobot.config.CustomerServiceProperties;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.stream.IntStream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * {@link OpenAiCompatibleEmbeddingClient} 的单元测试 —— <b>起一个本地 HTTP 服务</b>,
 * 不连外网、不烧钱。
 *
 * <p>验的是最要命的那条:<b>厂商的单请求上限</b>。
 * 百炼 {@code text-embedding-v3} 实测最多 10 条,11 条直接 400 ——
 * 而「切块 → 向量化」那条链路不知道各厂商的上限是几,配错了不该让整份知识库文件失败。
 *
 * <p>⚠️ 底层是 Spring AI 的 {@code OpenAiEmbeddingModel}(OpenAI 官方 Java SDK),
 * 所以这个测试顺带也验了「SDK 打过来的是不是 OpenAI 格式的请求」。
 */
class OpenAiCompatibleEmbeddingClientTests {

    /** 本地假服务 */
    private static HttpServer server;

    /** 每次请求带了几条文本(用来断言切批行为) */
    private static final List<Integer> batchSizes = new ArrayList<>();

    @BeforeAll
    static void startServer() throws IOException {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/embeddings", exchange -> {
            String body = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
            JsonNode input = JsonSupport.readTree(body).path("input");
            int size = input.size();
            batchSizes.add(size);

            // 回一个 OpenAI 风格的响应:每个 input 一个 2 维向量
            StringBuilder sb = new StringBuilder("{\"object\":\"list\",\"data\":[");
            for (int i = 0; i < size; i++) {
                if (i > 0) {
                    sb.append(',');
                }
                sb.append("{\"object\":\"embedding\",\"index\":").append(i).append(",\"embedding\":[0.1,0.2]}");
            }
            sb.append("],\"model\":\"stub\",\"usage\":{\"prompt_tokens\":1,\"total_tokens\":1}}");

            byte[] out = sb.toString().getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "application/json");
            exchange.sendResponseHeaders(200, out.length);
            try (OutputStream os = exchange.getResponseBody()) {
                os.write(out);
            }
        });
        server.start();
    }

    @AfterAll
    static void stopServer() {
        server.stop(0);
    }

    @BeforeEach
    void resetBatchSizes() {
        batchSizes.clear();
    }

    /** 造一个指向本地假服务的客户端 */
    private static OpenAiCompatibleEmbeddingClient client(int dimensions) {
        CustomerServiceProperties properties = new CustomerServiceProperties();
        properties.getEmbedding().setBaseUrl("http://127.0.0.1:" + server.getAddress().getPort());
        properties.getEmbedding().setApiKey("test-key");
        properties.getEmbedding().setModel("text-embedding-v3");
        properties.getEmbedding().setDimensions(dimensions);
        // catalog 传 null:key 自己配了,不会去借
        return new OpenAiCompatibleEmbeddingClient(properties, null);
    }

    /** 造 N 条文本 */
    private static List<String> texts(int n) {
        return IntStream.range(0, n).mapToObj(i -> "文本" + i).toList();
    }

    @Test
    @DisplayName("不超过上限 → 一次请求就够")
    void singleRequestWithinLimit() {
        OpenAiCompatibleEmbeddingClient client = client(2);

        List<float[]> vectors = client.embed(texts(10));

        assertEquals(10, vectors.size(), "返回的向量条数要和入参一致");
        assertEquals(List.of(10), batchSizes, "10 条应该一次发完");
    }

    @Test
    @DisplayName("超过上限 → 自动切成几批发出去,结果条数不变")
    void splitsOversizedBatch() {
        OpenAiCompatibleEmbeddingClient client = client(2);

        // ⚠️ 百炼单请求最多 10 条:不切的话这一整个请求直接 400,一份文件就废了
        List<float[]> vectors = client.embed(texts(25));

        assertEquals(25, vectors.size(), "切批不能少给向量");
        assertEquals(List.of(10, 10, 5), batchSizes, "应该切成 10 + 10 + 5 三批发出去");
        for (float[] vector : vectors) {
            assertEquals(2, vector.length, "每个向量的维度都要对");
        }
    }

    @Test
    @DisplayName("上游返回的维度对不上 → 报错(别把坏向量塞进数据库)")
    void dimensionMismatchFails() {
        // 假服务只回 2 维,这里配 3 维 → 对不上
        OpenAiCompatibleEmbeddingClient client = client(3);

        EmbeddingClient.EmbeddingException e = assertThrows(EmbeddingClient.EmbeddingException.class,
                () -> client.embed(texts(1)));
        assertTrue(e.getMessage().contains("维度"), "报错要说清楚是维度的问题:" + e.getMessage());
    }

    @Test
    @DisplayName("单请求上限 → 报出来是 10(百炼的协议级限制,不是本地配置)")
    void exposesVendorLimit() {
        assertEquals(10, client(2).maxBatchSize());
    }
}
