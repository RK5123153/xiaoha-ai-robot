package com.quanxiaoha.xiaohaairobot.config;

import org.mybatis.spring.annotation.MapperScan;
import org.springframework.context.annotation.Configuration;

/**
 * MyBatis Plus 配置 —— 扫描 Mapper 接口。
 *
 * <p>{@code @MapperScan} 的路径要和 Mapper 接口所在包完全一致
 * ({@code com.quanxiaoha.xiaohaairobot.domain.mapper});路径写错不会报错,只是 Mapper 扫不到,
 * 到用的时候才抛 "NoSuchBeanDefinitionException"。
 *
 * <p>⚠️ 这里<b>没有</b>装分页插件({@code PaginationInnerInterceptor}):历史消息用的是
 * <b>游标分页</b>(行值比较 {@code (create_time, id) < (?, ?)},见 {@code ChatMessageMapper}),
 * 自己写的 SQL 就能把游标当<b>索引边界</b>用;而 MP 的插件只能做 OFFSET 分页,
 * 还得为它引一个 {@code mybatis-plus-jsqlparser} 依赖(它还会多跑一条 COUNT(*))。
 * 真要加「页码式」的分页接口时,再把插件装回来。
 */
@Configuration
@MapperScan("com.quanxiaoha.xiaohaairobot.domain.mapper")
public class MybatisPlusConfig {
}
