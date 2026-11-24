package com.quanxiaoha.xiaohaairobot.config;

import org.mybatis.spring.annotation.MapperScan;
import org.springframework.context.annotation.Configuration;

/**
 * MyBatis Plus 配置 —— 扫描 Mapper 接口。
 *
 * <p>{@code @MapperScan} 的路径要和 Mapper 接口所在包完全一致
 * ({@code com.quanxiaoha.xiaohaairobot.domain.mapper});路径写错不会报错,只是 Mapper 扫不到,
 * 到用的时候才抛 "NoSuchBeanDefinitionException"。
 */
@Configuration
@MapperScan("com.quanxiaoha.xiaohaairobot.domain.mapper")
public class MybatisPlusConfig {
}
