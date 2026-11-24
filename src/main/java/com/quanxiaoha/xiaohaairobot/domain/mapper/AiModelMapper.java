package com.quanxiaoha.xiaohaairobot.domain.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.quanxiaoha.xiaohaairobot.domain.dos.AiModelDO;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;

import java.util.List;

/**
 * 模型清单 Mapper —— 对应表 {@code t_ai_model}。
 *
 * <p>继承 {@link BaseMapper} 拿到 insert / selectById / updateById / deleteById 等通用能力,
 * 下面几个是这张表特有的查询。
 */
public interface AiModelMapper extends BaseMapper<AiModelDO> {

    /**
     * 列出所有<b>启用</b>的模型,按排序号排 —— 前端模型选择器用这个。
     *
     * <p>排序号相同时按 id 兜底,保证顺序稳定(否则同 sort_no 的行每次查出来的顺序可能不一样)。
     */
    @Select("SELECT * FROM t_ai_model WHERE enabled = true ORDER BY sort_no, id")
    List<AiModelDO> listEnabled();

    /**
     * 按模型 ID(code)查一行 —— 走唯一索引 {@code uk_ai_model_code}。
     *
     * @param code 模型 ID
     * @return 查不到返回 null
     */
    @Select("SELECT * FROM t_ai_model WHERE code = #{code}")
    AiModelDO selectByCode(@Param("code") String code);
}
