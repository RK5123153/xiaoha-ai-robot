package com.quanxiaoha.xiaohaairobot.controller;

import com.quanxiaoha.xiaohaairobot.aspect.ApiOperationLog;
import com.quanxiaoha.xiaohaairobot.domain.dos.AiModelDO;
import com.quanxiaoha.xiaohaairobot.service.AiModelCatalogService;
import com.quanxiaoha.xiaohaairobot.utils.Response;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.annotation.Resource;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;

/**
 * 模型清单接口 —— 数据来自 PostgreSQL 的 {@code t_ai_model} 表。
 *
 * <p>前端模型选择器用这个接口拉清单:改数据库(加模型、改展示名、调顺序、停用某个模型)不用改代码、不用发版。
 *
 * <p>⚠️ 这里只给「展示信息」;厂商的 api-key / base-url 仍然在 application-models.yml 里,不会出现在接口响应里。
 */
@RestController
@RequestMapping("/v13")
@Tag(name = "模型清单 · PostgreSQL", description = "/v13/models —— 模型选择器清单(数据源 t_ai_model)")
public class ModelCatalogController {

    /** 模型清单服务(带 30 秒内存缓存) */
    @Resource
    private AiModelCatalogService catalogService;

    /**
     * 列出所有<b>当前调得通</b>的模型,按排序号排 —— 前端模型选择器用这个。
     *
     * <p>⚠️ 只给「provider 配了 key」的模型 —— 清单里可能列着当前环境连不上的模型
     * (比如 deepseek 的 key 只有生产环境有),用户点一下才发现调不通,白跑一趟还像出了 bug。
     * 不传 {@code model=} 时走的是默认模型,那个永远可用,不在清单里也不影响。
     */
    @GetMapping("/models")
    @ApiOperationLog(description = "查询模型清单")
    public Response<List<ModelInfo>> models() {
        return Response.success(catalogService.listUsable().stream()
                .map(ModelInfo::from)
                .toList());
    }

    /**
     * 模型条目的对外形状 —— 只暴露前端要用的字段。
     *
     * @param code        模型 ID(调用时 {@code ?model=} 传它)
     * @param name        展示名
     * @param provider    provider 名(对应 application-models.yml 里的 app.models.&lt;provider&gt;)
     * @param description 模型说明(前端展示用;库里没填就是 null)
     * @param webSearch   是否支持联网搜索
     */
    public record ModelInfo(String code, String name, String provider,
                            String description, boolean webSearch) {

        static ModelInfo from(AiModelDO m) {
            return new ModelInfo(
                    m.getCode(),
                    m.getName(),
                    m.getProvider(),
                    m.getDescription(),
                    Boolean.TRUE.equals(m.getWebSearch()));
        }
    }
}
