package com.quanxiaoha.xiaohaairobot.domain.dos;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

import java.time.Instant;

/**
 * AI 模型清单 DO —— 对应表 {@code t_ai_model}。
 *
 * <p>这张表管的是「<b>展示</b>清单」:前端模型选择器展示哪些模型、展示名、描述、排序、是否启用;
 * 厂商的连接参数(api-key / base-url)仍然放在 application-models.yml 里 —— 密钥不该进数据库。
 *
 * <p>{@code code} 是真实模型 ID(比如 {@code deepseek-chat}),同时也是调用方 {@code ?model=} 能用的取值;
 * {@code provider} 指向 application-models.yml 里的 provider 名,两段拼起来才是完整路由信息。
 */
@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
@TableName("t_ai_model")
public class AiModelDO {

    /** 主键,数据库自增 */
    @TableId(type = IdType.AUTO)
    private Long id;

    /** 模型 ID(真实模型名,不是别名);全局唯一 */
    private String code;

    /** 展示名(前端显示用,比如「DeepSeek-V3」) */
    private String name;

    /** provider 名 —— 对应 application-models.yml 里的 app.models.&lt;provider&gt; */
    private String provider;

    /** 模型简介(前端模型选择器里的说明文字) */
    private String description;

    /** 是否支持联网搜索 */
    private Boolean webSearch;

    /** 排序号,小的排前面 */
    private Integer sortNo;

    /** 是否启用(false = 前端不展示) */
    private Boolean enabled;

    /** 创建时间(数据库默认值 CURRENT_TIMESTAMP) */
    private Instant createTime;

    /** 更新时间(数据库默认值 CURRENT_TIMESTAMP) */
    private Instant updateTime;
}
