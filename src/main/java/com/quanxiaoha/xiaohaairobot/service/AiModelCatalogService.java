package com.quanxiaoha.xiaohaairobot.service;

import com.quanxiaoha.xiaohaairobot.config.ModelCatalogProperties;
import com.quanxiaoha.xiaohaairobot.domain.dos.AiModelDO;
import com.quanxiaoha.xiaohaairobot.domain.mapper.AiModelMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

import java.util.List;
import java.util.Optional;

/**
 * 模型清单服务 —— 读 {@code t_ai_model} 表。
 *
 * <p><b>分工</b>:这张表管「<b>展示</b>」—— 前端模型选择器列出哪些模型、展示名、描述、排序、是否启用;
 * 厂商的连接参数(api-key / base-url / 别名)仍然在 application-models.yml 里 —— 密钥不该进数据库。
 *
 * <p>结果在内存里缓存一小段时间(默认 30 秒):改完数据库不用重启服务,最多等一个 TTL 生效;
 * 同时也避免每次聊天请求都去查一次库。
 */
@Service
public class AiModelCatalogService implements ModelCatalog {

    private static final Logger log = LoggerFactory.getLogger(AiModelCatalogService.class);

    /** 缓存有效期(毫秒)—— 改完数据库最多等这么久才生效 */
    private static final long CACHE_TTL_MILLIS = 30_000L;

    private final AiModelMapper mapper;

    /** 模型目录配置(app.models.*)—— 判断某个 provider 现在连不连得上 */
    private final ModelCatalogProperties catalog;

    /** 缓存体(读多写少,用 volatile 保证可见性) */
    private volatile List<AiModelDO> cached = List.of();
    /** 是否已经查过一次(含「查失败」也算,免得每次请求都去撞库) */
    private volatile boolean loaded = false;
    /** 上次查询时间 */
    private volatile long loadedAt = 0L;
    /** 刷新锁 —— 缓存过期时只放一个线程去查库 */
    private final Object refreshLock = new Object();

    public AiModelCatalogService(AiModelMapper mapper, ModelCatalogProperties catalog) {
        this.mapper = mapper;
        this.catalog = catalog;
    }

    /**
     * 列出所有启用的模型,按排序号排 —— 前端模型选择器用这个。
     *
     * <p>⚠️ 数据库不可用时<b>不抛异常</b>:返回上一次缓存(可能是空列表),别让「模型清单」拖垮聊天请求。
     */
    @Override
    public List<AiModelDO> listEnabled() {
        long now = System.currentTimeMillis();
        if (loaded && now - loadedAt < CACHE_TTL_MILLIS) {
            return cached;
        }
        synchronized (refreshLock) {
            now = System.currentTimeMillis();
            if (loaded && now - loadedAt < CACHE_TTL_MILLIS) {
                return cached;
            }
            try {
                List<AiModelDO> fresh = mapper.listEnabled();
                cached = List.copyOf(fresh);
                log.info("[model-catalog] 已刷新模型清单:{} 个启用", cached.size());
            } catch (RuntimeException e) {
                // 查失败:沿用旧缓存,等 TTL 到了再重试
                log.warn("[model-catalog] 读 t_ai_model 失败,沿用上一次缓存({} 个): {}",
                        cached.size(), e.getMessage());
            }
            loaded = true;
            loadedAt = now;
            return cached;
        }
    }

    /**
     * 列出「当前环境真能调」的模型 —— 前端模型选择器用这个。
     *
     * <p>和 {@link #listEnabled()} 的区别只有一条:<b>连不连得上</b>。
     * 那一条是「启用」的模型(不管 provider 有没有配 key),
     * 这条是「启用<b>且</b>provider 配了 key」的。
     *
     * <p>⚠️ <b>选择器不能把连不上的模型列出来</b>:用户挑一个、点发送,
     * 才收到一句「provider 'deepseek' 没有配置 API key」—— 白跑一趟,而且像出了 bug。
     * 列表只给能用的:调不通的模型根本不该出现在「我可以用哪些模型」这个问题下面。
     *
     * <p>默认模型({@code app.default-provider})不在清单里也不影响 ——
     * 前端不传 {@code model=} 时走的就是它,它永远可用。
     *
     * @return 能用的模型(按排序号)
     */
    public List<AiModelDO> listUsable() {
        return listEnabled().stream()
                .filter(m -> catalog.isProviderReady(m.getProvider()))
                .toList();
    }

    /**
     * 按模型 ID(code)找一行 —— 目前没有调用方({@code ?model=} 的路由走 {@code ChatModelRouter} 自己的清单查找)。
     *
     * <p>只认「启用」的模型:停用的模型不该还能被调起来。
     *
     * @param code 模型 ID(大小写不敏感 —— 调用方会先转小写)
     */
    public Optional<AiModelDO> findEnabledByCode(String code) {
        if (code == null || code.isBlank()) {
            return Optional.empty();
        }
        String probe = code.strip();
        return listEnabled().stream()
                .filter(m -> m.getCode() != null && m.getCode().equalsIgnoreCase(probe))
                .findFirst();
    }
}
