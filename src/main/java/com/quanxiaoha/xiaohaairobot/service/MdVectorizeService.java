package com.quanxiaoha.xiaohaairobot.service;

import com.quanxiaoha.xiaohaairobot.config.CustomerServiceProperties;
import com.quanxiaoha.xiaohaairobot.domain.dos.AiCustomerServiceMdStorageDO;
import com.quanxiaoha.xiaohaairobot.domain.mapper.AiCustomerServiceMdStorageMapper;
import com.quanxiaoha.xiaohaairobot.domain.mapper.VectorStoreMapper;
import com.quanxiaoha.xiaohaairobot.enums.AiCustomerServiceMdStatusEnum;
import com.quanxiaoha.xiaohaairobot.support.EmbeddingClient;
import com.quanxiaoha.xiaohaairobot.support.MarkdownChunker;
import com.quanxiaoha.xiaohaairobot.support.MarkdownFileStore;
import com.quanxiaoha.xiaohaairobot.utils.JsonUtil;
import lombok.extern.slf4j.Slf4j;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 问答文件的<b>异步切分 + 向量化</b>。
 *
 * <p>上传接口只落库、状态记「待处理」,真正的切分和向量化在这儿做 ——
 * 向量化要调 embedding 接口(按量计费、耗时秒级),放在同步请求里 HTTP 早超时了。
 *
 * <p>处理链路:领任务(待处理 → 向量化中)→ 读文件 → 切块 → 批量向量化 → 批量写向量 →
 * 标记完成(回写 chunk_count / vector_count);任何一步失败都标记「失败」并记下原因。
 *
 * <p>⚠️ <b>状态流转不能跳</b>:「待处理(0)」→「向量化中(1)」→「已完成(2)/失败(3)」。
 * 中间那一步「向量化中」是<b>防重复消费</b>用的:多实例部署时,
 * 两个实例的轮询线程可能同时看到同一条「待处理」的任务。
 */
@Service
@Slf4j
public class MdVectorizeService {

    /** 问答文件 Mapper */
    private final AiCustomerServiceMdStorageMapper mdMapper;

    /** 向量 Mapper */
    private final VectorStoreMapper vectorMapper;

    /** 文件落盘仓库 */
    private final MarkdownFileStore fileStore;

    /** 向量化客户端 */
    private final EmbeddingClient embeddingClient;

    /** 切块器 */
    private final MarkdownChunker chunker;

    /** 配置 */
    private final CustomerServiceProperties.Vectorize config;

    /** 一次最多送多少条文本去向量化 */
    private final int embeddingBatchSize;

    public MdVectorizeService(AiCustomerServiceMdStorageMapper mdMapper,
                              VectorStoreMapper vectorMapper,
                              MarkdownFileStore fileStore,
                              EmbeddingClient embeddingClient,
                              MarkdownChunker chunker,
                              CustomerServiceProperties properties) {
        this.mdMapper = mdMapper;
        this.vectorMapper = vectorMapper;
        this.fileStore = fileStore;
        this.embeddingClient = embeddingClient;
        this.chunker = chunker;
        this.config = properties.getVectorize();
        this.embeddingBatchSize = Math.max(1, properties.getEmbedding().getBatchSize());
    }

    /**
     * 把「卡住」的任务放回待处理 —— 回收了多少个。
     *
     * @param staleSeconds 卡住多久算超时(秒)
     * @return 放回去的行数
     */
    public int resetStaleTasks(long staleSeconds) {
        return mdMapper.resetStaleTasks(
                AiCustomerServiceMdStorageMapper.STATUS_PENDING,
                AiCustomerServiceMdStorageMapper.STATUS_VECTORIZING,
                staleSeconds);
    }

    /**
     * 启动时把「卡住」的任务放回待处理。
     *
     * <p>⚠️ <b>为什么启动时要做</b>:进程在「向量化中」那一步被杀掉(发版、重启、OOM),
     * 那一行会永远卡在「向量化中」—— 轮询只挑「待处理」的,谁也不会再碰它。
     * 文件永远进不了检索,前端只看到一句「向量化中」,没人知道它已经卡死了。
     *
     * <p>⚠️ <b>只回收「卡够久」的</b>(默认 5 分钟):别的实例可能正在正常处理一个大文件,
     * 一启动就把它的任务抢走,等于同一份文件被向量化两遍 —— embedding 接口白花钱,
     * 向量表里还会多出一份重复的向量。
     */
    @EventListener(ApplicationReadyEvent.class)
    public void recoverStaleTasks() {
        try {
            int reset = resetStaleTasks(config.getStaleTaskSeconds());
            if (reset > 0) {
                log.warn("[vectorize] 启动时把 {} 个卡住的任务放回待处理(超过 {} 秒还在「向量化中」)",
                        reset, config.getStaleTaskSeconds());
            }
        } catch (RuntimeException e) {
            // ⚠️ 回收失败不该挡住启动:最坏是那些任务继续卡着,不影响别的功能
            log.warn("[vectorize] 启动时回收卡住的任务失败:{}", e.getMessage());
        }
    }

    /**
     * 轮询:领取待处理的文件并向量化。
     *
     * <p>⚠️ <b>固定间隔轮询而不是「上传完立刻触发」</b>:前者天然支持多实例
     * (每个实例都能领任务),而且服务重启后不用管「上次处理到哪了」——
     * 库里还停在「待处理」的文件,下一轮自然会被领走。
     *
     * <p>⚠️ <b>{@code fixedDelay} 不是 fixedRate</b>:fixedRate 是「上次没跑完就开始下一次」,
     * 上游慢的时候会堆任务;fixedDelay 是「跑完再等这么久」。
     */
    @Scheduled(fixedDelayString = "${app.customer-service.vectorize.poll-interval-ms:15000}",
            initialDelayString = "${app.customer-service.vectorize.poll-interval-ms:15000}")
    public void poll() {
        if (!config.isEnabled()) {
            return;
        }
        List<Long> ids = claimTasks(config.getTaskBatchSize());
        if (ids.isEmpty()) {
            return;
        }
        for (Long id : ids) {
            try {
                vectorize(id);
            } catch (Exception e) {
                // ⚠️ 一个文件失败不能拖垮整轮 —— 记失败状态,继续处理下一个
                log.error("[vectorize] 文件 {} 处理失败", id, e);
                markFailed(id, e.getMessage());
            }
        }
    }

    /**
     * 领取待处理的任务 —— 「待处理」改成「向量化中」。
     *
     * <p>⚠️ <b>不用开事务</b>:领取是<b>一条 SQL</b>(CTE 里 UPDATE ... RETURNING),
     * 「挑任务 + 改状态 + 拿 ID」天然原子。开了事务反而没用 ——
     * {@code @Transactional} 走代理才生效,这里是自己调自己(不走代理),注解是空转的。
     *
     * @param limit 最多领几个
     * @return 领到的文件 ID
     */
    public List<Long> claimTasks(int limit) {
        return mdMapper.claimPending(
                AiCustomerServiceMdStorageMapper.STATUS_PENDING,
                AiCustomerServiceMdStorageMapper.STATUS_VECTORIZING,
                limit);
    }

    /**
     * 处理一个文件:读文件 → 切块 → 向量化 → 写向量 → 标记完成。
     *
     * @param mdStorageId 文件 ID
     */
    public void vectorize(long mdStorageId) {
        AiCustomerServiceMdStorageDO record = mdMapper.selectById(mdStorageId);
        if (record == null) {
            return;
        }
        // ⚠️ 已经被别人领走了(状态不是「向量化中」)就跳过 —— 多实例下防重复处理
        if (!Integer.valueOf(AiCustomerServiceMdStatusEnum.VECTORIZING.getCode()).equals(record.getStatus())) {
            log.info("[vectorize] 文件 {} 状态是 {},不是「向量化中」,跳过", mdStorageId, record.getStatus());
            return;
        }

        // ── 1. 读文件 ───────────────────────────────────────────
        String markdown = readContent(record);

        // ── 2. 切块 ─────────────────────────────────────────────
        List<MarkdownChunker.Chunk> chunks = chunker.chunk(markdown);
        if (chunks.isEmpty()) {
            // 空文件 / 全是空白 → 没东西可向量化,直接算完成(不是失败)
            mdMapper.markCompleted(mdStorageId, AiCustomerServiceMdStorageMapper.STATUS_COMPLETED, 0, 0, embeddingClient.model());
            log.info("[vectorize] 文件 {} 没有内容,直接标记完成", mdStorageId);
            return;
        }
        log.info("[vectorize] 文件 {} 切成 {} 块(原文 {} 字)", mdStorageId, chunks.size(), markdown.length());

        // ── 3. 向量化(分批)──────────────────────────────────────
        List<float[]> vectors = embedAll(chunks);

        // ── 4. 写向量(一条 SQL 插完)─────────────────────────────
        String payload = buildPayload(chunks, vectors);
        vectorMapper.insertBatch(mdStorageId, embeddingClient.model(), payload);

        // ── 5. 标记完成 ─────────────────────────────────────────
        mdMapper.markCompleted(mdStorageId, AiCustomerServiceMdStorageMapper.STATUS_COMPLETED,
                    chunks.size(), chunks.size(), embeddingClient.model());
        log.info("[vectorize] 文件 {} 向量化完成:{} 块 / {} 向量,model={}",
                mdStorageId, chunks.size(), vectors.size(), embeddingClient.model());
    }

    /** 读文件内容(按库里记的相对路径) */
    private String readContent(AiCustomerServiceMdStorageDO record) {
        Path path = fileStore.resolve(record.getFilePath());
        if (!Files.isRegularFile(path)) {
            throw new IllegalStateException("文件不存在:" + record.getFilePath());
        }
        try {
            // ⚠️ 明确用 UTF-8:Windows 上 new String(bytes) 用的是系统默认编码(GBK),
            //    中文 Markdown 会变成乱码,切出来的知识块全是垃圾。
            return new String(Files.readAllBytes(path), StandardCharsets.UTF_8);
        } catch (IOException e) {
            throw new IllegalStateException("读文件失败:" + record.getFilePath(), e);
        }
    }

    /** 分批向量化 */
    private List<float[]> embedAll(List<MarkdownChunker.Chunk> chunks) {
        List<float[]> all = new ArrayList<>(chunks.size());
        int batchSize = Math.max(1, embeddingBatchSize);
        for (int from = 0; from < chunks.size(); from += batchSize) {
            int to = Math.min(chunks.size(), from + batchSize);
            List<String> texts = new ArrayList<>(to - from);
            for (int i = from; i < to; i++) {
                texts.add(chunks.get(i).content());
            }
            List<float[]> batch = embeddingClient.embed(texts);
            if (batch.size() != texts.size()) {
                throw new IllegalStateException("向量化返回的条数不对(要 " + texts.size()
                        + " 条,实际 " + batch.size() + " 条)");
            }
            all.addAll(batch);
        }
        return all;
    }

    /** 拼批量插入用的 JSON 数组 */
    private String buildPayload(List<MarkdownChunker.Chunk> chunks, List<float[]> vectors) {
        List<Map<String, Object>> rows = new ArrayList<>(chunks.size());
        for (int i = 0; i < chunks.size(); i++) {
            MarkdownChunker.Chunk chunk = chunks.get(i);
            Map<String, Object> row = new LinkedHashMap<>();
            row.put("chunkIndex", chunk.index());
            row.put("content", chunk.content());
            Map<String, Object> metadata = new LinkedHashMap<>();
            metadata.put("heading", chunk.heading());
            metadata.put("chunkIndex", chunk.index());
            row.put("metadata", metadata);
            row.put("embedding", toVectorLiteral(vectors.get(i)));
            row.put("tokenCount", chunk.tokenCount());
            rows.add(row);
        }
        return JsonUtil.toJsonString(rows);
    }

    /** float[] → pgvector 的字面量形式 {@code [0.1,-0.2,...]} */
    public static String toVectorLiteral(float[] vector) {
        StringBuilder sb = new StringBuilder(vector.length * 12 + 2);
        sb.append('[');
        for (int i = 0; i < vector.length; i++) {
            if (i > 0) {
                sb.append(',');
            }
            sb.append(vector[i]);
        }
        sb.append(']');
        return sb.toString();
    }

    /**
     * 标记失败 —— 记下原因,运营在前端能看到「为什么没成功」。
     *
     * @param mdStorageId 文件 ID
     * @param reason      失败原因(太长会被截到列宽以内)
     */
    public void markFailed(long mdStorageId, String reason) {
        String message = (reason == null) ? "未知错误" : reason;
        if (message.length() > 500) {
            // error_msg 是 varchar(500),超了插入会报错,那就连失败状态都记不下来了
            message = message.substring(0, 500);
        }
        mdMapper.markFailed(mdStorageId, AiCustomerServiceMdStorageMapper.STATUS_FAILED, message);
    }
}
