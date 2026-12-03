package com.quanxiaoha.xiaohaairobot.service;

import org.springframework.ai.document.Document;

import java.io.IOException;
import java.util.List;

/**
 * Elasticsearch 文档块 —— 关键词召回那一路的<b>存储</b>。
 *
 * <p>⚠️ <b>这一路是「加」上去的,不是「换」掉向量那一路的</b>:
 * 向量召回管语义(「怎么加入星球」),ES 管字面(「A3052」「退款政策是什么」),
 * 两路的结果最后用 RRF 融合(见 {@code RagService})。
 *
 * <p>⚠️ <b>文档 ID 复用 PGVector 里的那个</b>:向量库和 ES 里存的是<b>同一批块</b>,
 * ID 一致才能在融合时按 ID 对上(见 {@code MdVectorizeService#deterministicId})。
 *
 * <p>⚠️ <b>ES 挂了不能影响别的功能</b>:关键词召回是「锦上添花」的一路,
 * 写失败记日志、读失败当「没命中」—— 向量那一路照常(见 {@code EsChunkServiceImpl})。
 */
public interface EsChunkService {

    /**
     * 确保索引存在 —— 不存在就按预定义的字段建一个。
     *
     * <p>⚠️ <b>幂等</b>:索引已经在了就直接返回(不会报「索引已存在」)。
     *
     * @throws IOException ES 连不上 / 建索引失败
     */
    void ensureIndex() throws IOException;

    /**
     * 批量写入文档块。
     *
     * <p>⚠️ <b>幂等</b>:ES 的 {@code _id} 就是块的 ID,同一批内容重复写会<b>覆盖</b>同一条文档,
     * 不会插出两份一样的 —— 重新向量化、老数据重灌都不用先手动清理。
     *
     * @param documents 文档块(要带 {@code mdStorageId} 等元数据)
     * @throws IOException 写失败(有单条失败也算失败)
     */
    void saveChunks(List<Document> documents) throws IOException;

    /**
     * 按文件 ID 删除这个文件写进 ES 的所有文档块。
     *
     * <p>⚠️ <b>删文件时必须一起调</b>:不然这些块还留在索引里,
     * 照样会被检索到、照样会被当成引用出处给用户看(内容还是已经删掉的知识)。
     *
     * @param fileId 文件 ID
     * @throws IOException ES 连不上 / 删除失败
     */
    void deleteByFileId(Long fileId) throws IOException;

    /**
     * 关键词检索 —— 按问题里的字面词去索引里找最像的几块。
     *
     * <p>⚠️ <b>ES 挂了当「没命中」处理</b>:返回空列表,不抛异常 ——
     * 关键词召回挂了,向量那一路还能继续干活(见 {@code RagService}）。
     *
     * @param question 用户的问题
     * @param kbId     知识库 ID;null = 不按知识库过滤
     * @param limit    最多返回几条
     * @return 命中的块(按相关度从高到低);没有命中 / ES 不可用 = 空列表
     */
    List<Document> search(String question, Long kbId, int limit);
}
