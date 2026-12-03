package com.quanxiaoha.xiaohaairobot;

import com.baomidou.mybatisplus.core.MybatisConfiguration;
import com.baomidou.mybatisplus.extension.spring.MybatisSqlSessionFactoryBean;
import com.quanxiaoha.xiaohaairobot.config.ModelCatalogProperties;
import com.quanxiaoha.xiaohaairobot.domain.mapper.AiCustomerServiceFileStorageMapper;
import com.quanxiaoha.xiaohaairobot.domain.mapper.AiCustomerServiceMdStorageMapper;
import com.quanxiaoha.xiaohaairobot.domain.mapper.AiCsKnowledgeBaseMapper;
import com.quanxiaoha.xiaohaairobot.domain.mapper.AiModelMapper;
import com.quanxiaoha.xiaohaairobot.domain.mapper.ChatMapper;
import com.quanxiaoha.xiaohaairobot.domain.mapper.ChatMessageMapper;
import com.quanxiaoha.xiaohaairobot.domain.mapper.CustomerServiceFileListMapper;
import com.quanxiaoha.xiaohaairobot.domain.mapper.FileChunkInfoMapper;
import org.apache.ibatis.mapping.Environment;
import org.apache.ibatis.session.SqlSessionFactory;
import org.apache.ibatis.session.defaults.DefaultSqlSessionFactory;
import org.apache.ibatis.transaction.jdbc.JdbcTransactionFactory;
import org.springframework.jdbc.datasource.DriverManagerDataSource;

import javax.sql.DataSource;

/**
 * 测试用的 MyBatis Plus 会话工厂 —— <b>不起 Spring 上下文</b>。
 *
 * <p>为什么不用 {@code @SpringBootTest}:那会把整个应用拉起来(Cassandra 连接、MCP 客户端起 node 子进程),
 * 而本项目的单元测试约定是「不起 Spring 上下文、不连 Cassandra、不烧 token」。
 * 这里只手工搭一个 SqlSessionFactory,连的是真 PostgreSQL —— 查表名、列名映射、SQL 对不对,都能验出来。
 *
 * <p>默认走 <b>p6spy</b>(和开发环境一致),控制台会打印实际执行的 SQL + 耗时;关掉:
 * {@code -Dpostgres.p6spy=false} 或环境变量 {@code POSTGRES_P6SPY=false}。
 *
 * <p>连接参数走系统属性 / 环境变量,和 application-dev.yml 保持同一套名字:
 * {@code -Dpostgres.url=... -Dpostgres.username=... -Dpostgres.password=...}
 * 或环境变量 {@code POSTGRES_URL / POSTGRES_USERNAME / POSTGRES_PASSWORD}。
 */
public final class MybatisTestSupport {

    /** 和 application-dev.yml 里的默认值保持一致 */
    private static final String DEFAULT_URL = "jdbc:postgresql://192.168.100.101:5432/robot";
    private static final String DEFAULT_USER = "postgres";
    private static final String DEFAULT_PASSWORD = "postgres";

    /** 要不要走 p6spy(打印实际执行的 SQL) */
    private static final boolean P6SPY_ENABLED = !"false".equalsIgnoreCase(
            prop("postgres.p6spy", "true"));

    private MybatisTestSupport() {
    }

    /** 数据源 */
    public static DataSource dataSource() {
        DriverManagerDataSource ds = new DriverManagerDataSource();
        String url = prop("postgres.url", DEFAULT_URL);
        if (P6SPY_ENABLED) {
            // ⚠️ spy.properties 里 deregisterdrivers=true,会把真实的 pg 驱动从 DriverManager 里摘掉;
            //    而 DriverManagerDataSource 走的是 DriverManager.getConnection ——
            //    所以 URL 必须带 jdbc:p6spy: 前缀,否则报 "No suitable driver"。
            ds.setDriverClassName("com.p6spy.engine.spy.P6SpyDriver");
            ds.setUrl(withSpyPrefix(url));
        } else {
            ds.setDriverClassName("org.postgresql.Driver");
            ds.setUrl(url);
        }
        ds.setUsername(prop("postgres.username", DEFAULT_USER));
        ds.setPassword(prop("postgres.password", DEFAULT_PASSWORD));
        return ds;
    }

    /** 给 URL 补上 p6spy 前缀(已经有了就别重复加) */
    private static String withSpyPrefix(String url) {
        if (url.startsWith("jdbc:p6spy:")) {
            return url;
        }
        String real = url.startsWith("jdbc:") ? url.substring("jdbc:".length()) : url;
        return "jdbc:p6spy:" + real;
    }

    /**
     * 会话工厂 —— 注册各个 Mapper 接口。
     *
     * <p>{@code mapUnderscoreToCamelCase} 打开:Java 字段驼峰 ↔ 数据库列下划线(chatUuid ↔ chat_uuid)。
     */
    public static SqlSessionFactory sessionFactory() throws Exception {
        MybatisSqlSessionFactoryBean bean = new MybatisSqlSessionFactoryBean();
        bean.setDataSource(dataSource());
        MybatisConfiguration configuration = new MybatisConfiguration();
        configuration.setMapUnderscoreToCamelCase(true);
        addMappers(configuration);
        bean.setConfiguration(configuration);
        return bean.getObject();
    }

    /**
     * 一个<b>会话自己管事务</b>的会话工厂 —— {@code commit()} / {@code rollback()} 真的会生效。
     *
     * <p>⚠️ <b>为什么需要它</b>:默认那个工厂({@link #sessionFactory()})走的是 MyBatis-Plus 的
     * {@code MybatisSqlSessionFactoryBean},事务工厂是 Spring 的 {@code SpringManagedTransactionFactory} ——
     * <b>提交/回滚都归 Spring 管,它自己一个都不碰</b>,连接一直是 {@code autoCommit=true}。
     * 也就是说:在默认工厂开的会话里,每条语句当场就提交了,<b>压根没有「回滚」这回事</b>。
     * <p>要测「事务回滚之后数据还在不在」(比如「失败标记会不会被外层回滚带走」),
     * 就得用这个工厂:{@code JdbcTransactionFactory} 会真的把 {@code commit}/{@code rollback}
     * 落到连接上。
     *
     * @return 会话工厂
     * @throws Exception 搭工厂失败
     */
    public static SqlSessionFactory transactionalSessionFactory() throws Exception {
        Environment environment = new Environment("transactional", new JdbcTransactionFactory(), dataSource());
        MybatisConfiguration configuration = new MybatisConfiguration(environment);
        configuration.setMapUnderscoreToCamelCase(true);
        addMappers(configuration);
        return new DefaultSqlSessionFactory(configuration);
    }

    /** 注册各个 Mapper 接口(两个工厂共用) */
    private static void addMappers(MybatisConfiguration configuration) {
        configuration.addMapper(AiModelMapper.class);
        configuration.addMapper(ChatMapper.class);
        configuration.addMapper(ChatMessageMapper.class);
        configuration.addMapper(AiCustomerServiceMdStorageMapper.class);
        configuration.addMapper(AiCustomerServiceFileStorageMapper.class);
        configuration.addMapper(CustomerServiceFileListMapper.class);
        configuration.addMapper(FileChunkInfoMapper.class);
        configuration.addMapper(AiCsKnowledgeBaseMapper.class);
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

    /**
     * 一份最小可用的模型配置(和 application-models.yml 的默认值对齐)——
     * 给 {@code ChatSessionService} 用:新建会话时要拿默认模型名填 {@code t_chat.model}。
     */
    public static ModelCatalogProperties catalog() {
        ModelCatalogProperties catalog = new ModelCatalogProperties();
        catalog.setDefaultProvider("minimax");
        ModelCatalogProperties.ProviderConfig cfg = new ModelCatalogProperties.ProviderConfig();
        cfg.setDefaultModel("MiniMax-M3");
        catalog.getModels().put("minimax", cfg);
        return catalog;
    }
}
