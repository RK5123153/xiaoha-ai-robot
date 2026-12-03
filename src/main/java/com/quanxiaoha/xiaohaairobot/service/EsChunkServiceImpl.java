package com.quanxiaoha.xiaohaairobot.service;

import co.elastic.clients.elasticsearch.ElasticsearchClient;
import co.elastic.clients.elasticsearch._types.ElasticsearchException;
import co.elastic.clients.elasticsearch._types.Refresh;
import co.elastic.clients.elasticsearch.core.BulkRequest;
import co.elastic.clients.elasticsearch.core.BulkResponse;
import co.elastic.clients.elasticsearch.core.DeleteByQueryResponse;
import co.elastic.clients.elasticsearch.core.SearchRequest;
import co.elastic.clients.elasticsearch.core.SearchResponse;
import co.elastic.clients.elasticsearch.core.search.Hit;
import com.quanxiaoha.xiaohaairobot.config.CustomerServiceProperties;
import com.quanxiaoha.xiaohaairobot.support.KnowledgeMetadata;
import lombok.extern.slf4j.Slf4j;
import org.springframework.ai.document.Document;
import org.springframework.stereotype.Service;

import java.io.IOException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Elasticsearch 文档块 —— 关键词召回那一路的实现。
 *
 * <p><b>索引长什么样</b>(一个 chunk 一条文档):
 * <pre>
 *   _id                 不分词 —— 复用 PGVector 里的块 ID,融合时按 ID 对上
 *   content             text    —— 建索引 ik_max_word,查询 ik_smart
 *   file_id             keyword —— 归属文件 ID(按它清理)
 *   kb_id               keyword —— 归属知识库(按它过滤)
 *   original_file_name  keyword —— 原始文件名(给用户看出处)
 *   chunk_index         integer —— 块序号
 *   heading             keyword —— 标题路径(面包屑,同节去重用)
 * </pre>
 *
 * <p>⚠️ <b>为什么建索引用 ik_max_word、查询用 ik_smart</b>:
 * 建索引时切得细一点(「加入星球」会切出「加入」「入星」「星球」……)，
 * 召回时切得干净一点(「加入」「星球」）。细的那份留在索引里当候选，
 * 干净的那份拿去比对 —— 命中面更宽，又不会拿「入星」这种碎片去误命中。
 *
 * <p>⚠️ <b>正文分词器是 IK,得先在 ES 上装好 analysis-ik 插件</b>:
 * 没装的话建索引就失败(analyzer [ik_max_word] not found)。
 * 装不了的话把 {@code analyzer} 改成 {@code standard} 也能跑 ——
 * 但 {@code standard} 把中文按<b>单字</b>切,召回质量差一截,别当成平替。
 *
 * <p>⚠️ <b>ES 不可用时不能拖垮别的功能</b>:关键词召回是「锦上添花」的一路,
 * 写失败记日志、读失败当「没命中」—— 向量那一路照常
 * (和 {@code KeywordChunkSearch} 一样的取舍)。
 */
@Service
@Slf4j
public class EsChunkServiceImpl implements EsChunkService {

    /** 索引里的字段名 —— 和建索引时的映射一一对应 */
    public static final String FIELD_CONTENT = "content";
    public static final String FIELD_FILE_ID = "file_id";
    public static final String FIELD_KB_ID = "kb_id";
    public static final String FIELD_ORIGINAL_FILE_NAME = "original_file_name";
    public static final String FIELD_CHUNK_INDEX = "chunk_index";
    public static final String FIELD_HEADING = "heading";

    /** ES 客户端 */
    private final ElasticsearchClient elasticsearchClient;

    /** ES 相关的配置 */
    private final CustomerServiceProperties.Elasticsearch config;

    public EsChunkServiceImpl(ElasticsearchClient elasticsearchClient,
                              CustomerServiceProperties properties) {
        this.elasticsearchClient = elasticsearchClient;
        this.config = properties.getElasticsearch();
    }

    @Override
    public void ensureIndex() throws IOException {
        String indexName = config.getIndexName();
        if (indexExists(indexName)) {
            return;
        }
        try {
            elasticsearchClient.indices().create(c -> c
                    .index(indexName)
                    // 本地环境:1 个主分片、0 个副本就够(单节点)
                    .settings(s -> s.numberOfShards("1").numberOfReplicas("0"))
                    .mappings(m -> m
                            // 正文:建索引用 ik_max_word(切得细),查询用 ik_smart(词干净,减少误命中)
                            .properties(FIELD_CONTENT, p -> p.text(t -> t
                                    .analyzer("ik_max_word")
                                    .searchAnalyzer("ik_smart")))
                            // 归属文件 ID —— 按它清理这个文件的所有块
                            .properties(FIELD_FILE_ID, p -> p.keyword(k -> k))
                            // 归属知识库 —— 按它过滤(没归到任何知识库的文件存空串)
                            .properties(FIELD_KB_ID, p -> p.keyword(k -> k))
                            // 原始文件名:给用户看「这句是知识库里哪一条说的」
                            .properties(FIELD_ORIGINAL_FILE_NAME, p -> p.keyword(k -> k))
                            .properties(FIELD_CHUNK_INDEX, p -> p.integer(i -> i))
                            // 标题路径(面包屑):同节去重靠它
                            .properties(FIELD_HEADING, p -> p.keyword(k -> k))));
            log.info("[es] 索引 [{}] 创建成功", indexName);
        } catch (ElasticsearchException e) {
            // ⚠️ 并发:两个实例同时发现索引不存在,都会去建 —— 后建的那个会撞上
            //    resource_already_exists_exception。撞上了不算错:索引已经在了,正是我们要的。
            if (!indexExists(indexName)) {
                throw e;
            }
            log.info("[es] 索引 [{}] 已存在(并发创建,忽略)", indexName);
        }
    }

    @Override
    public void saveChunks(List<Document> documents) throws IOException {
        if (documents == null || documents.isEmpty()) {
            return;
        }
        ensureIndex();

        String indexName = config.getIndexName();
        int batchSize = Math.max(1, config.getBulkBatchSize());
        int written = 0;

        for (int from = 0; from < documents.size(); from += batchSize) {
            int to = Math.min(documents.size(), from + batchSize);
            List<Document> batch = documents.subList(from, to);

            BulkRequest.Builder bulk = new BulkRequest.Builder();
            int skipped = 0;
            for (Document document : batch) {
                Map<String, Object> source = toSource(document);
                if (source == null) {
                    skipped++;
                    continue;
                }
                bulk.operations(op -> op.index(idx -> idx
                        .index(indexName)
                        // ⚠️ _id 直接复用 PGVector 里的块 ID:
                        //    同一个块在两边是同一个标识,融合时按 ID 就能对上;
                        //    同一份内容重复写会覆盖同一条文档,天然幂等。
                        .id(document.getId())
                        .document(source)));
            }
            // ⚠️ 最后一批等一次 refresh:文件紧接着就要标记「已完成」,
            //    不等的话可能出现「文件已完成、但 ES 里还查不到」的窗口
            //    (ES 默认 1 秒才刷新一次索引)。
            if (to >= documents.size()) {
                bulk.refresh(Refresh.WaitFor);
            }

            BulkResponse response = elasticsearchClient.bulk(bulk.build());
            // ⚠️ bulk 是「整体请求成功、单条可能失败」的模式 —— 必须逐条检查,
            //    不检查的话失败的那几条会被静默丢掉(向量表里却已经有了),
            //    表现就是「搜到了向量、搜不到字面」。
            if (response.errors()) {
                response.items().forEach(item -> {
                    if (item.error() != null) {
                        log.error("[es] 写入失败, docId={}, 原因:{}", item.id(), item.error().reason());
                    }
                });
                throw new IOException("ES 批量写入存在失败项");
            }
            written += batch.size() - skipped;
        }
        log.info("[es] 批量写入成功,本批文档块数量: {}", written);
    }

    @Override
    public void deleteByFileId(Long fileId) throws IOException {
        String indexName = config.getIndexName();
        if (!indexExists(indexName)) {
            // 索引都还没有,说明从来没写过东西 —— 没什么可删的
            log.info("[es] 索引 [{}] 还不存在,跳过删除", indexName);
            return;
        }
        DeleteByQueryResponse response = elasticsearchClient.deleteByQuery(d -> d
                .index(indexName)
                .query(q -> q.term(t -> t
                        .field(FIELD_FILE_ID)
                        .value(String.valueOf(fileId))))
                // 删完立刻刷新索引,让变更立马生效(不然删除要等 1 秒才生效)
                .refresh(true));
        log.info("[es] 按文件删除完成, fileId: {}, 删除文档块数量: {}", fileId, response.deleted());
    }

    @Override
    public List<Document> search(String question, Long kbId, int limit) {
        if (question == null || question.isBlank() || limit <= 0) {
            return List.of();
        }
        String indexName = config.getIndexName();
        try {
            if (!indexExists(indexName)) {
                return List.of();
            }
            SearchRequest request = buildSearchRequest(question, kbId, limit);
            SearchResponse<Map> response = elasticsearchClient.search(request, Map.class);
            List<Hit<Map>> hits = response.hits().hits();
            if (hits == null || hits.isEmpty()) {
                return List.of();
            }
            // ⚠️ 分数门槛:绝对门槛 + 相对门槛(拿「这次最好的那条」当尺子)
            double floor = scoreFloor(hits);
            List<Document> documents = new ArrayList<>(hits.size());
            for (Hit<Map> hit : hits) {
                if (hit.score() != null && hit.score() < floor) {
                    continue;
                }
                Document document = toDocument(hit);
                if (document != null) {
                    documents.add(document);
                }
            }
            return documents;
        } catch (IOException | ElasticsearchException e) {
            // ⚠️ 查不到就当「没有关键词命中」 —— 关键词召回是「锦上添花」的一路,
            //    它挂了不能影响向量检索那条主路(用户照样能问答)
            log.warn("[es] 关键词检索失败,按「没有命中」处理: {}", e.getMessage());
            return List.of();
        }
    }

    /**
     * 组装检索请求 —— 正文用 match(交给 IK 分词),知识库用 term 过滤。
     *
     * <p>⚠️ <b>知识库过滤是「精确对上」</b>:索引里 {@code kb_id} 为空串的文档
     * (没归到任何知识库的)对<b>任何</b>知识库都不算数 ——
     * 否则「商城的问题」能把「星球的知识」捞出来,多知识库隔离就白做了。
     * 这个口径必须和向量路({@code eq(kbId, N)})、PG 字面路
     * ({@code m.kb_id = N})一字不差,否则三路看到的文件集合不一样。
     *
     * @param question 用户的问题
     * @param kbId     知识库 ID;null = 不按知识库过滤(查全部)
     * @param limit    最多取几条
     * @return 检索请求
     */
    private SearchRequest buildSearchRequest(String question, Long kbId, int limit) {
        SearchRequest.Builder builder = new SearchRequest.Builder()
                .index(config.getIndexName())
                .size(limit)
                .query(q -> q.bool(b -> {
                    // ⚠️ 放在 must 里(不是 filter):放在 filter 里就不算分了,
                    //    min_score / 排序全都失效
                    b.must(m -> m.match(mm -> mm.field(FIELD_CONTENT).query(question)));
                    if (kbId != null) {
                        // ⚠️ term 精确匹配:索引里的 kb_id 是 keyword(不分词),存的是字符串
                        b.filter(f -> f.term(t -> t
                                .field(FIELD_KB_ID)
                                .value(String.valueOf(kbId))));
                    }
                    return b;
                }));

        double minScore = config.getMinScore();
        if (minScore > 0) {
            // ⚠️ min_score 要求算分:不显式打开 track_scores,分数可能不准
            builder.minScore(minScore).trackScores(true);
        }
        return builder.build();
    }

    /** 索引在不在 */
    private boolean indexExists(String indexName) throws IOException {
        return elasticsearchClient.indices().exists(e -> e.index(indexName)).value();
    }

    /**
     * 算这次的分数门槛 —— 绝对门槛和相对门槛取高的那个。
     *
     * <p>⚠️ <b>相对门槛是主力</b>:BM25 的绝对分数跟着语料走(实测:相关的问句最低 1.06 分,
     * 无关的问句最高 1.87 分 —— 两段是重叠的,固定门槛根本分不开),
     * 但「这次最好的那条是它的几分之几」这个比例是稳的。
     * (道理和向量那边的 {@code distanceMargin} 一样:拿最好的那条当尺子。)
     *
     * @param hits 命中(按分数从高到低)
     * @return 分数下限
     */
    private double scoreFloor(List<Hit<Map>> hits) {
        double floor = config.getMinScore();
        double ratio = config.getScoreRatio();
        if (ratio <= 0) {
            return floor;
        }
        Double top = hits.get(0).score();
        if (top == null) {
            return floor;
        }
        return Math.max(floor, top * ratio);
    }

    /**
     * 文档块 → ES 文档体(字段名和建索引时的映射一一对应)。
     *
     * @param document 文档块
     * @return 文档体;没有 {@code mdStorageId} 就返回 null(这块没法按文件清理,不能写进去)
     */
    private Map<String, Object> toSource(Document document) {
        Map<String, Object> metadata = document.getMetadata();
        Object mdStorageId = metadata.get(KnowledgeMetadata.MD_STORAGE_ID);
        if (mdStorageId == null) {
            log.warn("[es] 文档块 {} 没有 mdStorageId,跳过写入", document.getId());
            return null;
        }
        Map<String, Object> source = new LinkedHashMap<>();
        source.put(FIELD_CONTENT, document.getText());
        source.put(FIELD_FILE_ID, String.valueOf(mdStorageId));
        // ⚠️ 没有知识库的文件用空串表示(ES 不接受 null 值)——
        //    空串表示「没归到任何知识库」,按库过滤时它一条都匹配不上
        source.put(FIELD_KB_ID, text(metadata.get(KnowledgeMetadata.KB_ID)));
        // ⚠️ 其余字段一律用空串而不是 null:null 在 ES 里等于「字段不存在」,
        //    读回来的时候还得再判一次,不如统一成空串
        source.put(FIELD_ORIGINAL_FILE_NAME, text(metadata.get(KnowledgeMetadata.ORIGINAL_FILE_NAME)));
        source.put(FIELD_CHUNK_INDEX, intValue(metadata.get(KnowledgeMetadata.CHUNK_INDEX)));
        source.put(FIELD_HEADING, text(metadata.get(KnowledgeMetadata.HEADING)));
        return source;
    }

    /**
     * ES 命中 → 文档块(把索引里的字段还原成和向量库一样的元数据)。
     *
     * <p>⚠️ <b>元数据的键名必须和向量库那边一模一样</b>({@code mdStorageId} /
     * {@code originalFileName} / {@code chunkIndex} / {@code heading})——
     * 融合和拼上下文都按这些键取值(见 {@code RagService})。
     *
     * @param hit ES 命中
     * @return 文档块;正文为空就返回 null
     */
    @SuppressWarnings("unchecked")
    private Document toDocument(Hit<Map> hit) {
        Map<String, Object> source = hit.source();
        if (source == null) {
            return null;
        }
        String content = asString(source.get(FIELD_CONTENT));
        if (content == null || content.isBlank()) {
            return null;
        }
        Map<String, Object> metadata = new HashMap<>();
        // ⚠️ Spring AI 的 Document 不接受 null 的元数据值(会直接抛异常)—— 没有的就不放
        Long fileId = longValue(source.get(FIELD_FILE_ID));
        if (fileId != null) {
            metadata.put(KnowledgeMetadata.MD_STORAGE_ID, fileId);
        }
        // ⚠️ 知识库 ID 也要还原回来:这一路命中的块要和向量路的块「长得一样」,
        //    融合、拼上下文、算引用出处都按同一套元数据键取值
        Long kbId = longValue(source.get(FIELD_KB_ID));
        if (kbId != null) {
            metadata.put(KnowledgeMetadata.KB_ID, kbId);
        }
        String fileName = asString(source.get(FIELD_ORIGINAL_FILE_NAME));
        if (fileName != null) {
            metadata.put(KnowledgeMetadata.ORIGINAL_FILE_NAME, fileName);
        }
        Integer chunkIndex = intValue(source.get(FIELD_CHUNK_INDEX));
        if (chunkIndex != null) {
            metadata.put(KnowledgeMetadata.CHUNK_INDEX, chunkIndex);
        }
        String heading = asString(source.get(FIELD_HEADING));
        if (heading != null) {
            metadata.put(KnowledgeMetadata.HEADING, heading);
        }
        // ES 的相关度分数 —— 留着方便排查「这条为什么被捞上来」
        // ⚠️ 没有分数就不能放(和不带过滤器的其它字段一个道理:Document 不接受 null 值)
        if (hit.score() != null) {
            metadata.put(KnowledgeMetadata.ES_SCORE, hit.score());
        }
        return Document.builder()
                .id(hit.id())
                .text(content)
                .metadata(metadata)
                .build();
    }

    /** 元数据里的字符串;null 就是 null */
    private static String asString(Object value) {
        if (value == null) {
            return null;
        }
        String text = String.valueOf(value);
        return text.isEmpty() ? null : text;
    }

    /** 元数据里的字符串;null 变成空串(写进 ES 时用) */
    private static String text(Object value) {
        return value == null ? "" : String.valueOf(value);
    }

    /** 元数据里的数字 → long */
    private static Long longValue(Object value) {
        if (value instanceof Number number) {
            return number.longValue();
        }
        if (value == null) {
            return null;
        }
        try {
            return Long.valueOf(String.valueOf(value));
        } catch (NumberFormatException e) {
            return null;
        }
    }

    /** 元数据里的数字 → int */
    private static Integer intValue(Object value) {
        if (value instanceof Number number) {
            return number.intValue();
        }
        if (value == null) {
            return null;
        }
        try {
            return Integer.valueOf(String.valueOf(value));
        } catch (NumberFormatException e) {
            return null;
        }
    }
}
