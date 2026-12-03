package com.quanxiaoha.xiaohaairobot.support;

import com.quanxiaoha.xiaohaairobot.service.EsChunkService;
import org.springframework.ai.document.Document;

import java.io.IOException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/**
 * 桩 ES 文档块服务 —— 测试用,不连真的 ES。
 *
 * <p>它把「写了什么」「删了谁」都记下来,好断言双写 / 双删有没有发生;
 * 检索结果由测试自己摆好({@link #setSearchResult}),想验「ES 挂了」的降级
 * 就调 {@link #failSearch(boolean)}。
 *
 * <p>⚠️ 单测<b>不许碰真的 ES</b>:那台机器上的索引是给开发自测用的,
 * 测试往里写一堆假数据会把它弄脏(自测时看到的条数就不准了)。
 */
public class StubEsChunkService implements EsChunkService {

    /** 写进去的块(每次 saveChunks 追加) */
    private final List<Document> saved = new ArrayList<>();

    /** 删过的文件 ID(每次 deleteByFileId 追加) */
    private final List<Long> deleted = new ArrayList<>();

    /** 检索时返回的块 —— 测试自己摆好 */
    private List<Document> searchResult = List.of();

    /** 检索时故意抛异常(验「ES 挂了」的降级) */
    private boolean failSearch;

    /** 写失败时故意抛异常(验「ES 挂了」不影响向量那一路) */
    private boolean failSave;

    /** 索引建过几次 */
    private int ensureCount;

    /** 检索被调了几次 */
    private int searchCount;

    /** 最近一次检索要了几条(用来验「这一路捞多深」) */
    private int lastSearchLimit;

    @Override
    public void ensureIndex() throws IOException {
        ensureCount++;
    }

    @Override
    public void saveChunks(List<Document> documents) throws IOException {
        if (failSave) {
            throw new IOException("桩:故意失败");
        }
        saved.addAll(documents);
    }

    @Override
    public void deleteByFileId(Long fileId) throws IOException {
        deleted.add(fileId);
    }

    @Override
    public List<Document> search(String question, Long kbId, int limit) {
        searchCount++;
        lastSearchLimit = limit;
        if (failSearch) {
            throw new IllegalStateException("桩:故意失败");
        }
        if (searchResult.size() <= limit) {
            return searchResult;
        }
        return Collections.unmodifiableList(new ArrayList<>(searchResult.subList(0, limit)));
    }

    /** 摆好检索时该返回什么 */
    public void setSearchResult(List<Document> documents) {
        this.searchResult = documents;
    }

    /** 让检索抛异常(验降级) */
    public void failSearch(boolean fail) {
        this.failSearch = fail;
    }

    /** 让写入抛异常(验「ES 挂了不影响向量那一路」) */
    public void failSave(boolean fail) {
        this.failSave = fail;
    }

    /** 写进去过的块 */
    public List<Document> saved() {
        return Collections.unmodifiableList(saved);
    }

    /** 删过的文件 ID */
    public List<Long> deleted() {
        return Collections.unmodifiableList(deleted);
    }

    /** 建过几次索引 */
    public int ensureCount() {
        return ensureCount;
    }

    /** 检索被调了几次 */
    public int searchCount() {
        return searchCount;
    }

    /** 最近一次检索要了几条 */
    public int lastSearchLimit() {
        return lastSearchLimit;
    }
}
