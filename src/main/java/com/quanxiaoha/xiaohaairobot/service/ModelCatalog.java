package com.quanxiaoha.xiaohaairobot.service;

import com.quanxiaoha.xiaohaairobot.domain.dos.AiModelDO;

import java.util.List;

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
     * 列出所有<b>启用</b>的模型(按 {@code sort_no, id} 排)。
     *
     * <p>⚠️ 只给「启用」的:停用的模型不该还能被调起来。
     *
     * <p>之所以给整份清单而不是「按名字查一行」:调用方要按<b>两个</b>字段找
     * (模型 ID {@code code} 和展示名 {@code name}),给整份清单让调用方自己挑,
     * 就不用在接口上开两个几乎一样的查法。
     */
    List<AiModelDO> listEnabled();
}
