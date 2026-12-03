package com.quanxiaoha.xiaohaairobot.service;

import com.quanxiaoha.xiaohaairobot.config.CustomerServiceProperties;
import com.quanxiaoha.xiaohaairobot.domain.dos.AiCustomerServiceMdStorageDO;
import com.quanxiaoha.xiaohaairobot.domain.mapper.AiCustomerServiceMdStorageMapper;
import com.quanxiaoha.xiaohaairobot.enums.AiCustomerServiceMdStatusEnum;
import com.quanxiaoha.xiaohaairobot.support.EmbeddingClient;
import com.quanxiaoha.xiaohaairobot.support.KnowledgeDocumentReader;
import com.quanxiaoha.xiaohaairobot.support.KnowledgeMetadata;
import com.quanxiaoha.xiaohaairobot.support.MarkdownChunker;
import com.quanxiaoha.xiaohaairobot.support.MarkdownFileStore;
import lombok.extern.slf4j.Slf4j;
import org.springframework.ai.document.Document;
import org.springframework.ai.vectorstore.VectorStore;
import org.springframework.ai.vectorstore.filter.FilterExpressionBuilder;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * 问答文件的<b>异步切分 + 向量化</b>。
 *
 * <p>上传接口只落库、状态记「待处理」,真正的切分和向量化在这儿做 ——
 * 向量化要调 embedding 接口(按量计费、耗时秒级),放在同步请求里 HTTP 早超时了。
 *
 * <p>处理链路:领任务(待处理 → 向量化中)→ 读文件 → 解析 → 切块 → 写向量 → 标记完成
 * (回写 chunk_count / vector_count);任何一步失败都标记「失败」并记下原因。
 *
 * <p>⚠️ <b>支持的格式不止 Markdown</b>:读文件那一步按扩展名选 Reader
 * (Markdown / PDF / Word / TXT,见 {@link KnowledgeDocumentReader}),
 * 切块策略各格式共用同一套(见 {@link MarkdownChunker})。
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

    /** 向量库(Spring AI 的 VectorStore —— PGvector 实现) */
    private final VectorStore vectorStore;

    /** 文件落盘仓库 */
    private final MarkdownFileStore fileStore;

    /** 向量化客户端 */
    private final EmbeddingClient embeddingClient;

    /** 文件读取器(按扩展名选 Reader:Markdown / PDF / Word / TXT) */
    private final KnowledgeDocumentReader reader;

    /** 切块器 */
    private final MarkdownChunker chunker;

    /** ES 文档块(关键词召回那一路)—— 写向量之后双写一份进去 */
    private final EsChunkService esChunkService;

    /** 配置 */
    private final CustomerServiceProperties.Vectorize config;

    /** ES 那一路的配置(开关、索引名) */
    private final CustomerServiceProperties.Elasticsearch esConfig;

    /** 一次写多少块(一次 = 一次上游 embedding 请求 + 一次心跳) */
    private final int embeddingBatchSize;

    public MdVectorizeService(AiCustomerServiceMdStorageMapper mdMapper,
                              VectorStore vectorStore,
                              MarkdownFileStore fileStore,
                              EmbeddingClient embeddingClient,
                              KnowledgeDocumentReader reader,
                              MarkdownChunker chunker,
                              EsChunkService esChunkService,
                              CustomerServiceProperties properties) {
        this.mdMapper = mdMapper;
        this.vectorStore = vectorStore;
        this.fileStore = fileStore;
        this.embeddingClient = embeddingClient;
        this.reader = reader;
        this.chunker = chunker;
        this.esChunkService = esChunkService;
        this.config = properties.getVectorize();
        this.esConfig = properties.getElasticsearch();
        // ⚠️ 别超过厂商的单请求条数上限:百炼实测 10 条,11 条直接 400
        this.embeddingBatchSize = Math.clamp(
                properties.getEmbedding().getBatchSize(), 1, embeddingClient.maxBatchSize());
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
        resetStaleQuietly();
    }

    /**
     * 回收卡住的任务 —— 失败只记 WARN,不挡主流程。
     */
    private void resetStaleQuietly() {
        try {
            int reset = resetStaleTasks(config.getStaleTaskSeconds());
            if (reset > 0) {
                log.warn("[vectorize] 把 {} 个卡住的任务放回待处理(超过 {} 秒还在「向量化中」)",
                        reset, config.getStaleTaskSeconds());
            }
        } catch (RuntimeException e) {
            // ⚠️ 回收失败不该挡住主流程:最坏是那些任务继续卡着,不影响别的功能
            log.warn("[vectorize] 回收卡住的任务失败:{}", e.getMessage());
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
     *
     * <p>⚠️ <b>轮询是「事件」的兜底,不是并列的第二条路</b>:上传成功后事件会立刻触发一次向量化
     * (见 {@link #vectorizeById}),把「等下一轮轮询」的十几秒压到几乎为零。
     * 但事件会丢(进程正好在那个瞬间重启、线程池满了被拒),所以轮询必须一直在。
     */
    @Scheduled(fixedDelayString = "${app.customer-service.vectorize.poll-interval-ms:15000}",
            initialDelayString = "${app.customer-service.vectorize.poll-interval-ms:15000}")
    public void poll() {
        if (!config.isEnabled()) {
            return;
        }
        // ⚠️ 先回收「卡住」的任务,再领新的:
        //    每轮都回收一次(而不是只在启动时),才兜得住「进程活着、但某个任务卡死了」的情况
        //    (比如 embedding 接口挂在那儿不返回)。处理中的文件每批会碰一下心跳(见 touch),
        //    update_time 一直是新的,不会被误当成卡死。
        resetStaleQuietly();
        List<Long> ids = claimTasks(config.getTaskBatchSize());
        if (ids.isEmpty()) {
            return;
        }
        for (Long id : ids) {
            processClaimed(id);
        }
    }

    /**
     * 事件路径:领下<b>指定这一条</b>并处理。
     *
     * <p>⚠️ <b>「领」这一步不能省</b>:轮询线程和事件线程可能同时看中同一个文件
     * (轮询每 15 秒领一批「待处理」的,事件是上传完立刻来的)。谁先改掉状态谁处理,
     * 另一个拿到 0 行直接跳过 —— 这样同一份文件只会被向量化一次。
     *
     * @param mdStorageId 文件 ID
     */
    public void vectorizeById(long mdStorageId) {
        if (!config.isEnabled()) {
            return;
        }
        int claimed = mdMapper.claimOne(mdStorageId,
                AiCustomerServiceMdStorageMapper.STATUS_PENDING,
                AiCustomerServiceMdStorageMapper.STATUS_VECTORIZING);
        if (claimed == 0) {
            log.info("[vectorize] 文件 {} 没领到(状态不是「待处理」,多半已经被轮询线程领走了)", mdStorageId);
            return;
        }
        processClaimed(mdStorageId);
    }

    /**
     * 处理一条<b>已经领到手</b>的任务:切分 → 向量化 → 写向量 → 标记完成。
     *
     * <p>⚠️ <b>失败在这里被吃掉</b>(记日志 + 标记「失败」),不往外抛:
     * 两条调用路径(轮询线程 / 事件线程)都不该被一个文件的失败打断 ——
     * 轮询要接着处理下一个文件,事件线程更不能把异常抛回 HTTP 请求。
     *
     * @param mdStorageId 文件 ID
     */
    private void processClaimed(long mdStorageId) {
        try {
            vectorize(mdStorageId);
        } catch (Exception e) {
            // ⚠️ 一个文件失败不能拖垮整轮 —— 记失败状态,继续处理下一个
            log.error("[vectorize] 文件 {} 处理失败", mdStorageId, e);
            markFailed(mdStorageId, e.getMessage());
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
     * 处理一个文件:读文件 → 解析 → 切块 → 写向量 → 标记完成。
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
        //    ⚠️ **按扩展名选 Reader**(Markdown / PDF / Word / TXT):
        //    PDF 按页读、Word 和 txt 整篇读,读出来的都是「文档块」,
        //    超长的再交给下面的切块器按 token 拆。
        List<Document> sections = readDocuments(record);

        // ── 2. 切块 ──────────────────────────────────────────────
        //    ⚠️ 切块策略(面包屑 / 拆长节 / 重叠)在 MarkdownChunker 里,
        //    各格式共用同一套:Markdown 靠标题分节,PDF 靠分页,Word/txt 整篇再按 token 拆。
        List<MarkdownChunker.Chunk> chunks = chunker.chunk(sections);
        if (chunks.isEmpty()) {
            // 空文件 / 全是空白 → 没东西可向量化,直接算完成(不是失败)
            // ⚠️ 顺带把旧向量清掉:文件的内容是不可改的,正常走不到这里;
            //    但「清掉旧向量」这条不变式得无条件成立 —— 否则向量表里会留着一份
            //    「文件里已经没有的内容」,照样被检索到、照样被当成引用出处给用户看。
            vectorStore.delete(new FilterExpressionBuilder().eq("mdStorageId", mdStorageId).build());
            // ⚠️ ES 里那份也得清:不然索引里留着「文件里已经没有的内容」,
            //    关键词召回照样能把它捞上来(向量那一路清干净了,这一路还在)。
            deleteFromEs(mdStorageId);
            mdMapper.markCompleted(mdStorageId, AiCustomerServiceMdStorageMapper.STATUS_COMPLETED, 0, 0,
                    embeddingClient.model());
            log.info("[vectorize] 文件 {} 没有内容,直接标记完成", mdStorageId);
            return;
        }
        log.info("[vectorize] 文件 {} 解析出 {} 个文档块,切成 {} 块", mdStorageId, sections.size(), chunks.size());

        // ── 3. 写向量(分批:一批 = 一次上游 embedding 请求)────────
        //    ⚠️ 处理这几十秒里,文件可能已经被删了 —— 那就别再往向量表里塞它
        if (!mdMapper.existsById(mdStorageId)) {
            log.info("[vectorize] 文件 {} 在处理期间被删了,放弃写入向量", mdStorageId);
            return;
        }

        // ⚠️ ⚠️ **先把这个文件之前的向量清掉,再写新的** —— 这一步不能省。
        //    块的文档 ID 是确定性的(文件 ID + 块序号 算出来的 UUID),向量库按主键 upsert:
        //    新块会覆盖掉同序号的旧块,**但旧块比新块多出来的那几条会永远留在向量表里**。
        //    什么时候会多出来?改了切分参数(chunk-tokens / 重叠 / 切分开关)之后重新向量化:
        //    老切法切出 23 块、新切法只切出 20 块 —— 第 21~23 块是老内容,
        //    它们带着同一个 mdStorageId,文件还「活着」→ 照样会被检索到、
        //    照样会被当成引用出处给用户看(内容还是老切法切出来的半截)。
        //    教程里那句「每轮都要清理上一轮的测试数据,避免新旧文档块混在一起」说的就是这个。
        //
        //    ⚠️ 先删后写中间有个「这个文件一条向量都没有」的窗口 ——
        //    但检索侧只放「已完成」的文件(见 RagService#aliveMdStorageIds),
        //    这会儿文件的状态是「向量化中」→ 窗口里它压根不会被检索到。
        //    万一进程正好死在这个窗口里:这一行卡在「向量化中」,
        //    启动时的回收逻辑会把它放回「待处理」重跑一遍(见 recoverStaleTasks),自愈。
        vectorStore.delete(new FilterExpressionBuilder().eq("mdStorageId", mdStorageId).build());

        // ⚠️ 先把这一批块组装好(向量那边和 ES 那边要用**同一批** Document ——
        //    同一个 ID,融合时才能按 ID 对上)。
        List<Document> documents = new ArrayList<>(chunks.size());
        for (MarkdownChunker.Chunk chunk : chunks) {
            documents.add(toDocument(record, chunk));
        }

        int written = 0;
        for (int from = 0; from < documents.size(); from += embeddingBatchSize) {
            int to = Math.min(documents.size(), from + embeddingBatchSize);
            List<Document> batch = documents.subList(from, to);
            // ⚠️ 向量库自己会调 embedding 模型并 upsert(按文档 ID 覆盖),
            //    同一份文件重跑一次不会多出一份重复向量
            vectorStore.add(batch);
            written += batch.size();
            // 续命:告诉回收逻辑「我还活着」(见 touch 的注释)
            mdMapper.touch(mdStorageId, AiCustomerServiceMdStorageMapper.STATUS_VECTORIZING);
        }

        // ── 3.5 双写 ES(关键词召回那一路)────────────────────────
        //    ⚠️ 放在向量写完之后:ES 只是「多一路」,它挂了不该让已经写好的向量作废。
        //       失败只记日志 —— 文件照样标记完成,只是关键词那一路暂时没有它。
        writeToEs(mdStorageId, documents);

        // ── 4. 标记完成 ─────────────────────────────────────────
        mdMapper.markCompleted(mdStorageId, AiCustomerServiceMdStorageMapper.STATUS_COMPLETED,
                chunks.size(), written, embeddingClient.model());
        log.info("[vectorize] 文件 {} 向量化完成:{} 块 / {} 向量,model={}",
                mdStorageId, chunks.size(), written, embeddingClient.model());
    }

    /**
     * 双写 ES —— 把这一批块同步进 ES 索引。
     *
     * <p>⚠️ <b>先删旧块再写新块</b>:和向量那边一个道理(见上面 vectorStore.delete 那段注释)——
     * 改了切分参数重新向量化时,新切法可能比老切法少几块,
     * 多出来的那几块(老内容)会永远留在 ES 索引里,照样被检索到。
     *
     * <p>⚠️ <b>ES 的 {@code _id} 就是块的 ID</b>,重复写会覆盖同一条文档,
     * 所以这一步天然幂等 —— 老数据重灌也不会插出两份一样的。
     *
     * @param mdStorageId 文件 ID
     * @param documents   这一批块
     */
    private void writeToEs(long mdStorageId, List<Document> documents) {
        if (!esConfig.isEnabled() || documents.isEmpty()) {
            return;
        }
        try {
            deleteFromEs(mdStorageId);
            esChunkService.saveChunks(documents);
        } catch (Exception e) {
            // ⚠️ ES 双写失败不该让整个文件「失败」:向量已经写好了,
            //    把它标成失败等于白扔一次 embedding 的钱,还让用户重传一遍。
            //    记一条 ERROR,关键词那一路暂时没有这个文件,向量那一路照常用。
            log.error("[vectorize] ES 双写失败, fileId={}", mdStorageId, e);
        }
    }

    /**
     * 把这个文件在 ES 里的块清掉 —— 失败只记日志。
     *
     * @param mdStorageId 文件 ID
     */
    private void deleteFromEs(long mdStorageId) {
        if (!esConfig.isEnabled()) {
            return;
        }
        try {
            esChunkService.deleteByFileId(mdStorageId);
        } catch (Exception e) {
            log.error("[vectorize] ES 清理失败, fileId={}", mdStorageId, e);
        }
    }

    /**
     * 读文件 → 解析成文档块。
     *
     * <p>⚠️ <b>按扩展名选 Reader</b>:Markdown 解析成小节、PDF 按页、Word 和 txt 整篇。
     * 格式认不出来(库里存了个奇怪的文件名)直接抛业务异常 —— 这条链路是
     * 「上传时校验过格式」的异步线程,理论上不该走到这一步。
     *
     * @param record 文件记录
     * @return 文档块集合
     */
    private List<Document> readDocuments(AiCustomerServiceMdStorageDO record) {
        Path path = fileStore.resolve(record.getFilePath());
        if (!Files.isRegularFile(path)) {
            throw new IllegalStateException("文件不存在:" + record.getFilePath());
        }
        try {
            return reader.read(path, record.getOriginalFileName(), fileMetadata(record));
        } catch (IOException e) {
            throw new IllegalStateException("读文件失败:" + record.getFilePath(), e);
        }
    }

    /**
     * 附加到每个小节上的元数据 —— 文件 ID、原始文件名这些。
     *
     * <p>⚠️ <b>不放 null 值</b>:Spring AI 的 {@code Document} 不接受 null 的元数据值
     * (会直接抛 {@code metadata value cannot be null})。
     *
     * <p>⚠️ <b>知识库 ID 是「多知识库隔离」的命根子</b>:向量检索按它过滤
     * ({@code eq(kbId, N)},见 {@code RagService#kbFilter}),ES 那一路也靠它
     * (见 {@code EsChunkServiceImpl})。所以它必须和文件表的 {@code kb_id} 列一致。
     * <p>文件没归到任何知识库时(<b>老数据</b>才有这种情况,新上传的都会落到默认知识库),
     * 这里就<b>不放这个键</b> —— 少了它,按任何知识库过滤都匹配不上(正好是「不归任何库」的语义)。
     * <p>💡 文档 ID 是确定性的({@code md:{文件ID}:{块号}}):文件改了归属重新向量化,
     * 写的是<b>同一行</b>(覆盖),元数据跟着一起更新 —— 不会出现「归属改了、向量里的归属还是旧的」。
     */
    private static Map<String, Object> fileMetadata(AiCustomerServiceMdStorageDO record) {
        Map<String, Object> metadata = new HashMap<>();
        metadata.put(KnowledgeMetadata.MD_STORAGE_ID, record.getId());
        metadata.put(KnowledgeMetadata.ORIGINAL_FILE_NAME, record.getOriginalFileName());
        if (record.getKbId() != null) {
            metadata.put(KnowledgeMetadata.KB_ID, record.getKbId());
        }
        return metadata;
    }

    /**
     * 一个块 → 一个 {@link Document}(要写进向量库的)。
     *
     * <p>⚠️ <b>文档 ID 是确定性的</b>(文件 ID + 块序号 算出来的 UUID):
     * 向量库按主键 upsert,同一份文件重跑一次写的是<b>同一行</b>(覆盖),
     * 不会插出两份一样的向量 —— 天然幂等。
     */
    private Document toDocument(AiCustomerServiceMdStorageDO record, MarkdownChunker.Chunk chunk) {
        Map<String, Object> metadata = fileMetadata(record);
        metadata.put(KnowledgeMetadata.CHUNK_INDEX, chunk.index());
        metadata.put(KnowledgeMetadata.HEADING, chunk.heading());
        metadata.put(KnowledgeMetadata.EMBEDDING_MODEL, embeddingClient.model());
        metadata.put(KnowledgeMetadata.TOKEN_COUNT, chunk.tokenCount());
        return Document.builder()
                .id(deterministicId(record.getId(), chunk.index()))
                .text(chunk.content())
                .metadata(metadata)
                .build();
    }

    /**
     * 确定性 ID:同一个文件 + 同一个块序号,永远算出同一个 UUID。
     *
     * <p>⚠️ 用 UUID 而不是裸的「md-{id}-{序号}」:向量表的键是 uuid 类型。
     */
    private static String deterministicId(long mdStorageId, int chunkIndex) {
        String seed = "md:" + mdStorageId + ":" + chunkIndex;
        return UUID.nameUUIDFromBytes(seed.getBytes(StandardCharsets.UTF_8)).toString();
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
