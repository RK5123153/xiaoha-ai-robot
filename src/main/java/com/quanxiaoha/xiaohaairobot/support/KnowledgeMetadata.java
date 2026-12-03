package com.quanxiaoha.xiaohaairobot.support;

/**
 * 知识块的<b>元数据契约</b> —— 向量库 / ES / 文件表之间约定的键名。
 *
 * <p>⚠️ <b>为什么把这些字符串收拢到一处</b>:这些键名是「写」和「读」两边的接口 ——
 * {@code MdVectorizeService} 往里写,{@code RagService} / {@code EsChunkServiceImpl} /
 * {@code KeywordChunkSearch} 从里面取。两边只要有一个拼错,
 * <b>症状是「过滤条件一条都不匹配」</b>(不是报错,是静悄悄地召回 0 条)——
 * 这种错最难查:日志一切正常,就是「查不到知识」。
 * 收拢到一处,拼错的机会就少一个。
 *
 * <p>⚠️ <b>值和类型也要对齐</b>:{@link #KB_ID} 写进去的是<b>数字</b>
 * (Java 里的 {@code Long} → JSON 里是 {@code 1},不是 {@code "1"}),
 * 所以按它过滤时也得用数字比 ——
 * {@code eq(KB_ID, 1L)} 生成的 jsonpath 是 {@code $.kbId == 1},
 * 拿字符串比({@code eq(KB_ID, "1")})会生成 {@code $.kbId == "1"},<b>一条都匹配不上</b>。
 */
public final class KnowledgeMetadata {

    /** 归属文件 ID(文件存储表主键)—— 文件被删了,靠它把向量一起清掉 */
    public static final String MD_STORAGE_ID = "mdStorageId";

    /** 原始文件名 —— 引用出处要给用户看「这句是知识库里哪一条说的」 */
    public static final String ORIGINAL_FILE_NAME = "originalFileName";

    /** 块序号(同一文件里的第几块) */
    public static final String CHUNK_INDEX = "chunkIndex";

    /** 标题路径(面包屑)—— 同节去重靠它 */
    public static final String HEADING = "heading";

    /**
     * 所属知识库 ID —— <b>多知识库隔离就靠它</b>。
     *
     * <p>⚠️ <b>类型是数字</b>:写进去的是 {@code Long},JSON 里存成 {@code 1}。
     * 过滤时必须也用数字比(见类注释)。
     *
     * <p>⚠️ <b>它只是「写的时候记下的快照」</b>:文件真正属于哪个库,
     * 以文件表的 {@code kb_id} 列为准(见 {@code RagService#aliveMdStorageIds})。
     */
    public static final String KB_ID = "kbId";

    /** 实际用的向量模型 */
    public static final String EMBEDDING_MODEL = "embeddingModel";

    /** 块的 token 数 */
    public static final String TOKEN_COUNT = "tokenCount";

    /** ES 的相关度分数 —— 留着方便排查「这条为什么被捞上来」 */
    public static final String ES_SCORE = "esScore";

    private KnowledgeMetadata() {
    }
}
