package com.quanxiaoha.xiaohaairobot.config;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

import javax.sql.DataSource;
import java.sql.Connection;
import java.sql.Statement;

/**
 * PostgreSQL 连通性自检 —— <b>启动期</b>探一次库,连不上就让应用起不来。
 *
 * <p>⚠️ 为什么要有这个检查:数据源是<b>懒加载</b>的,没人在启动期碰它的话,
 * 一个写错的连接串(比如生产环境忘了给 {@code POSTGRES_URL},占位符原样留在 URL 里)
 * 根本不会报错 —— 服务照常启动,直到第一条对话落归档时才炸,那时候已经在线上跑了。
 *
 * <p>这个类和 {@code ChatMemoryConfig} 的思路一致:Cassandra 那边注入具体类就是为了「启动就失败」,
 * 这边用一次显式自检达到同样的效果,只是能把失败原因说得更清楚。
 *
 * <p>⚠️ 只有<b>启动期</b>这么严:服务跑起来之后数据库再掉线,归档失败只记 WARN(见
 * {@code ChatTurnRecorder#record}),不该让用户的对话跟着报 500 —— 归档是副业,对话才是主业。
 */
@Component
public class PostgreSqlStartupCheck {

    private static final Logger log = LoggerFactory.getLogger(PostgreSqlStartupCheck.class);

    public PostgreSqlStartupCheck(DataSource dataSource) {
        check(dataSource);
    }

    /**
     * 连一次库跑 {@code SELECT 1}。
     *
     * @throws IllegalStateException 连不上(启动直接失败)
     */
    private static void check(DataSource dataSource) {
        try (Connection connection = dataSource.getConnection();
             Statement statement = connection.createStatement();
             var rs = statement.executeQuery("SELECT 1")) {
            rs.next();
            log.info("[postgres] 数据源连通性检查通过");
        } catch (Exception e) {
            // ⚠️ 连 SQLException 一起兜住:URL 写错时驱动抛的是 RuntimeException
            //    (「Driver claims to not accept jdbcUrl」),不是 SQLException。
            throw new IllegalStateException(
                    "PostgreSQL 连不上 —— 请检查 spring.datasource.url / username / password"
                            + "(生产环境用 POSTGRES_URL / POSTGRES_USERNAME / POSTGRES_PASSWORD 环境变量)。"
                            + "⚠️ 如果 URL 里还带着 ${...} 占位符,说明对应的环境变量没给。"
                            + "原始错误:" + e.getMessage(),
                    e);
        }
    }
}
