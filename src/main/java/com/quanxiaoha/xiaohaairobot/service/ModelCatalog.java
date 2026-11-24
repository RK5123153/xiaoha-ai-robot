package com.quanxiaoha.xiaohaairobot.service;

import com.quanxiaoha.xiaohaairobot.domain.dos.AiModelDO;

import java.util.Optional;

/**
 * 模型清单的只读查询能力 —— {@code t_ai_model} 表的对外接口。
 *
 * <p>抽成接口只有一个原因:让 {@code ChatModelRouter} 能脱离数据库做单元测试
 * (本项目的单元测试约定是「不起 Spring 上下文、不连 Cassandra、不烧 token」,
 * 顺手也不该连 PostgreSQL)。实现见 {@link AiModelCatalogService}。
 */
@FunctionalInterface
public interface ModelCatalog {

    /**
     * 按模型 ID(code)找一行 —— 只认<b>启用</b>的模型(停用的不该还能被调起来)。
     *
     * @param code 模型 ID(大小写不敏感)
     * @return 找不到返回 {@link Optional#empty()}
     */
    Optional<AiModelDO> findEnabledByCode(String code);
}
