package com.quanxiaoha.xiaohaairobot.support;

import co.elastic.clients.elasticsearch.ElasticsearchClient;
import co.elastic.clients.json.jackson.Jackson3JsonpMapper;
import co.elastic.clients.transport.ElasticsearchTransport;
import co.elastic.clients.transport.rest5_client.Rest5ClientTransport;
import co.elastic.clients.transport.rest5_client.low_level.Rest5Client;
import org.apache.hc.core5.http.HttpHost;

import java.net.URI;

/**
 * 测试用的 ES 客户端 —— <b>不起 Spring 上下文</b>。
 *
 * <p>为什么不用 {@code @SpringBootTest}:那会把整个应用拉起来(Cassandra 连接、MCP 客户端起 node 子进程),
 * 而本项目的单元测试约定是「不起 Spring 上下文、不连 Cassandra、不烧 token」。
 *
 * <p>⚠️ <b>测试用的是<b>独立的索引</b>({@link #TEST_INDEX}),不是开发那个</b>:
 * 开发那个索引({@code rag_chunk})是自测时要手工查的,测试往里写一堆假数据会把它弄脏
 * —— 自测时看到的条数就不准了(和「单测不许碰生产向量表」一个道理)。
 *
 * <p>连接参数走系统属性 / 环境变量,和应用配置保持同一套名字:
 * {@code -Des.uri=http://host:9200} 或环境变量 {@code ES_URI}。
 */
public final class EsTestSupport {

    /** 和 application.yml 里的默认值保持一致 */
    public static final String DEFAULT_URI = "http://192.168.100.101:9200";

    /** 测试专用的索引名 —— 收尾时会删掉 */
    public static final String TEST_INDEX = "rag_chunk_test";

    private EsTestSupport() {
    }

    /**
     * 造一个 ES 客户端。
     *
     * @return ES 客户端
     */
    public static ElasticsearchClient client() {
        URI uri = URI.create(prop("es.uri", DEFAULT_URI));
        // ⚠️ HttpHost 的参数顺序是 (scheme, host, port) —— 写反了编译不过
        HttpHost host = new HttpHost(uri.getScheme(), uri.getHost(), uri.getPort());
        Rest5Client lowLevel = Rest5Client.builder(host).build();
        ElasticsearchTransport transport = new Rest5ClientTransport(lowLevel, new Jackson3JsonpMapper());
        return new ElasticsearchClient(transport);
    }

    /**
     * ES 是不是连得上 —— 连不上测试就跳过(assumption),别让整个构建挂掉。
     *
     * @param client ES 客户端
     * @return 连得上就是 true
     */
    public static boolean reachable(ElasticsearchClient client) {
        try {
            client.info();
            return true;
        } catch (Exception e) {
            return false;
        }
    }

    /**
     * 把测试索引删掉 —— 不在用户的 ES 上留东西。
     *
     * @param client ES 客户端
     */
    public static void dropTestIndex(ElasticsearchClient client) {
        try {
            client.indices().delete(d -> d.index(TEST_INDEX));
        } catch (Exception e) {
            // 索引本来就不在 —— 删不掉也无所谓
        }
    }

    /** 先找系统属性,再找环境变量,都没有就用兜底值 */
    private static String prop(String key, String fallback) {
        String value = System.getProperty(key);
        if (value != null && !value.isBlank()) {
            return value;
        }
        value = System.getenv(key.replace('.', '_').toUpperCase());
        return (value == null || value.isBlank()) ? fallback : value;
    }
}
