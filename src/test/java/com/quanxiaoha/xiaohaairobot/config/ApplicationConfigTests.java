package com.quanxiaoha.xiaohaairobot.config;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.boot.env.YamlPropertySourceLoader;
import org.springframework.core.env.PropertySource;
import org.springframework.core.io.ClassPathResource;

import java.io.IOException;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * {@code application.yml} 的结构守卫 —— 专盯<b>配置块被挂错层级</b>这种坑。
 *
 * <p>⚠️ <b>为什么需要这个测试</b>:YAML 是靠<b>缩进</b>表达层级的,缩进写错一级不会报错 ——
 * 它只会把一个配置块<b>悄悄挪到别的父节点下面</b>。
 * 真实踩过的例子:加 {@code spring.elasticsearch} 时把它写在了 {@code spring.ai:} 里面,
 * 结果后面那个 4 空格的 {@code mcp:} 块被它「接管」了 ——
 * {@code spring.ai.mcp.client.stdio.connections} 整个消失,
 * MCP 客户端启动时直接报 "The command can not be null",<b>整个应用起不来</b>。
 *
 * <p>⚠️ <b>这类错 IDE 不报、编译不报、跑单测也不报</b>(单测不起 Spring 上下文)——
 * 只有真把应用起起来才会炸。所以这里用「把 yml 摊平成属性键」的方式断言:
 * Spring 绑定的时候看到的就是这些键,所以测的就是同一件事。
 */
class ApplicationConfigTests {

    /** 摊平后的属性源(application.yml) */
    private static PropertySource<?> yaml() throws IOException {
        List<PropertySource<?>> sources = new YamlPropertySourceLoader()
                .load("application.yml", new ClassPathResource("application.yml"));
        assertFalse(sources.isEmpty(), "application.yml 应该能加载出属性源");
        return sources.get(0);
    }


    @Test
    @DisplayName("ES 连接配置挂在 spring 根下(不在 spring.ai 里面)")
    void elasticsearchConfigIsAtRoot() throws IOException {
        PropertySource<?> yaml = yaml();

        // ⚠️ PropertySource<?> 的 getProperty 返回的是「捕获类型」(等同 Object),得自己转一下
        String uris = (String) yaml.getProperty("spring.elasticsearch.uris");
        assertNotNull(uris, "ES 地址应该在 spring.elasticsearch.uris");
        // ⚠️ 这里读到的是**没解析的占位符**(占位符是绑定时才解析的),
        //    所以断的是「默认值对不对」,不是「最终值对不对」
        assertTrue(uris.contains("http://192.168.100.101:9200"),
                "ES 地址的默认值应该是虚拟机上的那个,实际 " + uris);
        assertNotNull(yaml.getProperty("spring.elasticsearch.connection-timeout"), "连接超时要配");
        assertNotNull(yaml.getProperty("spring.elasticsearch.socket-timeout"), "读写超时要配");
    }

    @Test
    @DisplayName("ES 业务配置挂在 app.customer-service 下面")
    void esBusinessConfigIsUnderCustomerService() throws IOException {
        PropertySource<?> yaml = yaml();

        assertNotNull(yaml.getProperty("app.customer-service.elasticsearch.enabled"), "总开关");
        assertNotNull(yaml.getProperty("app.customer-service.elasticsearch.index-name"), "索引名");
        assertNotNull(yaml.getProperty("app.customer-service.elasticsearch.recall-enabled"), "召回开关");
        assertNotNull(yaml.getProperty("app.customer-service.elasticsearch.min-score"), "绝对分数门槛");
        assertNotNull(yaml.getProperty("app.customer-service.elasticsearch.score-ratio"), "相对分数门槛");
    }

    @Test
    @DisplayName("检索策略配置挂在 app.customer-service 下面(混合检索的旋钮)")
    void retrievalConfigIsUnderCustomerService() throws IOException {
        PropertySource<?> yaml = yaml();

        assertNotNull(yaml.getProperty("app.customer-service.retrieval.hybrid-enabled"), "混合检索总开关");
        assertNotNull(yaml.getProperty("app.customer-service.retrieval.rrf-k"), "RRF 平滑常数");
        assertNotNull(yaml.getProperty("app.customer-service.retrieval.vector-top-k"), "向量路候选深度");
        assertNotNull(yaml.getProperty("app.customer-service.retrieval.keyword-top-k"), "PG 字面路候选深度");
        assertNotNull(yaml.getProperty("app.customer-service.retrieval.es-top-k"), "ES 路候选深度");

        // ⚠️ 「每路捞多深」曾经叫 elasticsearch.recall-size,后来挪到了 retrieval 下面 ——
        //    挪错了层级(比如写成了 app.retrieval.*)的话,配置会被静默忽略:
        //    绑定不上就用默认值,谁也看不出来。旧的那个不该再出现。
        assertNull(yaml.getProperty("app.customer-service.elasticsearch.recall-size"),
                "这一路捞多深已经挪到 retrieval.es-top-k 了,旧键不该再留着");
    }

    @Test
    @DisplayName("Rerank 配置挂在 app.customer-service 下面(精排的旋钮)")
    void rerankConfigIsUnderCustomerService() throws IOException {
        PropertySource<?> yaml = yaml();

        assertNotNull(yaml.getProperty("app.customer-service.rerank.enabled"), "总开关");
        assertNotNull(yaml.getProperty("app.customer-service.rerank.model"), "重排模型名");
        assertNotNull(yaml.getProperty("app.customer-service.rerank.api-url"), "接口地址");
        assertNotNull(yaml.getProperty("app.customer-service.rerank.api-key"), "API key(留空就借 embedding 的那把)");
        assertNotNull(yaml.getProperty("app.customer-service.rerank.top-n"), "重排后喂给模型的条数");
        assertNotNull(yaml.getProperty("app.customer-service.rerank.candidate-limit"), "送进重排的候选条数");
        assertNotNull(yaml.getProperty("app.customer-service.rerank.max-doc-chars"), "正文截断长度");
    }

    @Test
    @DisplayName("加 ES 配置不能把 spring.ai 底下原有的配置挤掉(缩进写错一级是静默的)")
    void springAiConfigIsIntact() throws IOException {
        PropertySource<?> yaml = yaml();

        // ⚠️ 向量库
        assertNotNull(yaml.getProperty("spring.ai.vectorstore.type"), "向量库类型");
        assertNotNull(yaml.getProperty("spring.ai.vectorstore.pgvector.table-name"), "向量表名");
        // ⚠️ MCP:两个 stdio 连接 + 一个 streamable-http 连接,都得带着 command / url
        assertNotNull(yaml.getProperty("spring.ai.mcp.client.stdio.connections.amap.command"),
                "amap 连接的 command(连接名写错会变成「只有 env、没有 command」)");
        assertNotNull(yaml.getProperty("spring.ai.mcp.client.stdio.connections.github.command"),
                "github 连接的 command");
        assertNotNull(yaml.getProperty("spring.ai.mcp.client.streamable-http.connections.qq.url"),
                "qq 连接的 url");
        // ⚠️ 聊天记忆
        assertNotNull(yaml.getProperty("spring.ai.chat.memory.repository.cassandra.keyspace"), "Cassandra 键空间");
    }
}
