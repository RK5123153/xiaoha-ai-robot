package com.quanxiaoha.xiaohaairobot;

import com.baomidou.mybatisplus.core.MybatisConfiguration;
import com.baomidou.mybatisplus.extension.spring.MybatisSqlSessionFactoryBean;
import com.quanxiaoha.xiaohaairobot.domain.mapper.AiModelMapper;
import com.quanxiaoha.xiaohaairobot.domain.mapper.ChatMapper;
import com.quanxiaoha.xiaohaairobot.domain.mapper.ChatMessageMapper;
import org.apache.ibatis.session.SqlSessionFactory;
import org.springframework.jdbc.datasource.DriverManagerDataSource;

import javax.sql.DataSource;

/**
 * 测试用的 MyBatis Plus 会话工厂 —— <b>不起 Spring 上下文</b>。
 *
 * <p>为什么不用 {@code @SpringBootTest}:那会把整个应用拉起来(Cassandra 连接、MCP 客户端起 node 子进程),
 * 而本项目的单元测试约定是「不起 Spring 上下文、不连 Cassandra、不烧 token」。
 * 这里只手工搭一个 SqlSessionFactory,连的是真 PostgreSQL —— 查表名、列名映射、SQL 对不对,都能验出来。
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

    private MybatisTestSupport() {
    }

    /** 数据源 */
    public static DataSource dataSource() {
        DriverManagerDataSource ds = new DriverManagerDataSource();
        ds.setDriverClassName("org.postgresql.Driver");
        ds.setUrl(prop("postgres.url", DEFAULT_URL));
        ds.setUsername(prop("postgres.username", DEFAULT_USER));
        ds.setPassword(prop("postgres.password", DEFAULT_PASSWORD));
        return ds;
    }

    /**
     * 会话工厂 —— 注册三个 Mapper 接口。
     *
     * <p>{@code mapUnderscoreToCamelCase} 打开:Java 字段驼峰 ↔ 数据库列下划线(chatUuid ↔ chat_uuid)。
     */
    public static SqlSessionFactory sessionFactory() throws Exception {
        MybatisSqlSessionFactoryBean bean = new MybatisSqlSessionFactoryBean();
        bean.setDataSource(dataSource());
        MybatisConfiguration configuration = new MybatisConfiguration();
        configuration.setMapUnderscoreToCamelCase(true);
        configuration.addMapper(AiModelMapper.class);
        configuration.addMapper(ChatMapper.class);
        configuration.addMapper(ChatMessageMapper.class);
        bean.setConfiguration(configuration);
        return bean.getObject();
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
