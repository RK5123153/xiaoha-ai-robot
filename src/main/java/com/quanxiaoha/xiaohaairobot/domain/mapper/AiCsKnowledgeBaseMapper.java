package com.quanxiaoha.xiaohaairobot.domain.mapper;

import com.quanxiaoha.xiaohaairobot.domain.dos.AiCsKnowledgeBaseDO;
import org.apache.ibatis.annotations.Select;

import java.util.List;

/**
 * 知识库 Mapper —— 读 {@code t_ai_cs_knowledge_base}。
 *
 * <p>⚠️ <b>这张表是只读的</b>:知识库的增删改不在本项目里做
 * (那是运营后台的事),这里只提供「列出可用的知识库」和「找默认知识库」两个查询。
 */
public interface AiCsKnowledgeBaseMapper {

    /**
     * 默认知识库的编码 —— 那一行是「请求没带知识库 ID 时」文件落地的归属。
     *
     * <p>⚠️ <b>用编码而不是写死 id</b>:id 是自增的,不同环境(开发库 / 生产库)
     * 很可能不是同一个值;而 {@code code = 'default'} 是约定好的,各环境一致。
     */
    String DEFAULT_KB_CODE = "default";

    /**
     * 列出启用中的知识库 —— 前端下拉框的选项就来自这里。
     *
     * @return 启用中的知识库(按 id 升序);一个都没有时返回空列表
     */
    @Select("""
            SELECT id, code, name, description, embedding_model, enabled, create_time, update_time
              FROM t_ai_cs_knowledge_base
             WHERE enabled = true
             ORDER BY id
            """)
    List<AiCsKnowledgeBaseDO> selectEnabled();

    /**
     * 查默认知识库的 ID —— 请求没带知识库 ID 时,文件落到它名下。
     *
     * @return 默认知识库的 ID;表里没有 {@code default} 那行时返回 null
     */
    @Select("""
            SELECT id
              FROM t_ai_cs_knowledge_base
             WHERE code = #{code}
             LIMIT 1
            """)
    Long selectIdByCode(@org.apache.ibatis.annotations.Param("code") String code);
}
