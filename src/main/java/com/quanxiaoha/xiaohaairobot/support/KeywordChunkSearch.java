package com.quanxiaoha.xiaohaairobot.support;

import com.quanxiaoha.xiaohaairobot.domain.mapper.AiCustomerServiceMdStorageMapper;
import com.quanxiaoha.xiaohaairobot.utils.JsonUtil;
import lombok.extern.slf4j.Slf4j;
import org.springframework.ai.document.Document;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

import javax.sql.DataSource;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * 关键词召回 —— 在向量表里按<b>字面</b>找知识块。
 *
 * <p>⚠️ <b>为什么要有这一路</b>:向量检索是按语义找的,
 * 「A3052」和「A3053」在语义上几乎一样(就差一位),embedding 算出来的向量也几乎重合 ——
 * 问「A3052 支持蓝牙吗」,召回的可能是 A3053 那一条。
 * 这类查询只能靠<b>字面匹配</b>兜住:问题里的 {@code A3052} 原封不动地出现在块里,那它就是对的。
 *
 * <p>⚠️ <b>为什么直接写 SQL,不用 VectorStore</b>:{@code VectorStore} 的检索接口只认向量,
 * 没有「按内容里的关键词过滤」这一说(它的 filter 只作用在 metadata 上)。
 * 而精确词恰恰是躺在<b>内容</b>里的(「A3052 支持蓝牙」这句话本身)。
 *
 * <p>⚠️ <b>字面匹配用 {@code strpos} 而不是 {@code LIKE}</b>:
 * {@code LIKE} 的 {@code %} 和 {@code _} 是通配符 —— 用户问的词里只要有一个下划线
 * ({@code ERR_0x8007}),{@code LIKE '%ERR_0x8007%'} 就会把 {@code _} 当成「任意一个字符」,
 * 匹配出一堆不相干的块。{@code strpos} 是纯粹的子串查找,没有通配符这回事。
 *
 * <p>⚠️ <b>没给内容列建索引</b>:这是个取舍。知识库通常就几百上千块,
 * 全表扫一遍(strpos)也就几毫秒;而建 trigram 索引要装 {@code pg_trgm} 扩展
 * (生产库的账号未必有建扩展的权限)。真到了几万块再回头加索引也不迟。
 */
@Component
@Slf4j
public class KeywordChunkSearch {

    /** 数据库访问(向量表 + 文件表) */
    private final JdbcTemplate jdbcTemplate;

    /** 向量表名(和应用配置一致) */
    private final String tableName;

    /**
     * @param dataSource 数据源
     * @param tableName  向量表名 —— 取 {@code spring.ai.vectorstore.pgvector.table-name}
     *                   (测试用的是**测试专用表**,不能碰生产表)
     */
    public KeywordChunkSearch(DataSource dataSource,
                              @org.springframework.beans.factory.annotation.Value(
                                      "${spring.ai.vectorstore.pgvector.table-name:t_vector_store}") String tableName) {
        this.jdbcTemplate = new JdbcTemplate(dataSource);
        this.tableName = safeTableName(tableName);
    }

    /**
     * 表名必须是「字母 / 数字 / 下划线」—— 它是要拼进 SQL 的(表名不能用占位符传)。
     *
     * <p>⚠️ 配置里的值不是「用户输入」,但它会被原样拼进 SQL ——
     * 拼之前先验一遍,免得谁手滑把配置写成 {@code t_vector_store; DROP TABLE ...}。
     *
     * @param tableName 配置里的表名
     * @return 校验过的表名;不合法就退回默认表
     */
    private static String safeTableName(String tableName) {
        if (tableName == null || !tableName.matches("[A-Za-z0-9_]+")) {
            return "t_vector_store";
        }
        return tableName;
    }

    /**
     * 按关键词做字面召回。
     *
     * <p>⚠️ <b>知识库过滤是「精确对上」</b>:{@code m.kb_id IS NULL} 的文件
     * (没归到任何知识库的)对<b>任何</b>知识库都不算数 ——
     * 否则「商城的问题」能把「星球的知识」捞出来,多知识库隔离就白做了。
     * 这个口径必须和向量路、ES 路一字不差(见 {@code RagService#kbFilter}、
     * {@code EsChunkServiceImpl#buildSearchRequest})。
     *
     * @param terms    关键词(见 {@link PreciseTermSupport#extract(String)})
     * @param kbId     知识库 ID;null = 查全部
     * @param limit    最多返回几条
     * @return 命中的知识块(按「命中关键词多的排前面」排序);没有就是空列表
     */
    public List<Document> search(List<String> terms, Long kbId, int limit) {
        if (terms == null || terms.isEmpty() || limit <= 0) {
            return List.of();
        }

        // WHERE 里的条件:内容里包含任意一个关键词
        StringBuilder where = new StringBuilder();
        for (String term : terms) {
            if (where.length() > 0) {
                where.append(" OR ");
            }
            where.append("strpos(lower(v.content), lower(?)) > 0");
        }

        String sql = """
                SELECT v.id, v.content, v.metadata
                  FROM %s v
                  JOIN t_ai_customer_service_md_storage m
                    ON m.id::text = (v.metadata ->> 'mdStorageId')
                 WHERE m.deleted = false
                   AND m.status = ?
                   AND (CAST(? AS bigint) IS NULL OR m.kb_id = CAST(? AS bigint))
                   AND (%s)
                 LIMIT ?
                """.formatted(tableName, where);

        // ⚠️ 占位符的值必须按它们在 **SQL 文本里出现的先后** 排 ——
        //    顺序错了不会报错,只会把「状态码」当成「关键词」去查,查出来的东西莫名其妙
        List<Object> params = new ArrayList<>();
        params.add(AiCustomerServiceMdStorageMapper.STATUS_COMPLETED);
        params.add(kbId);
        params.add(kbId);
        params.addAll(terms);
        params.add(limit);

        List<Document> hits;
        try {
            hits = jdbcTemplate.query(sql, (rs, rowNum) -> {
                Map<String, Object> metadata = parseMetadata(rs.getString("metadata"));
                return Document.builder()
                        .id(rs.getString("id"))
                        .text(rs.getString("content"))
                        .metadata(metadata)
                        .build();
            }, params.toArray());
        } catch (RuntimeException e) {
            // ⚠️ 查不到就当没有关键词命中 —— 关键词召回是「锦上添花」的一路,
            //    它挂了不能影响向量检索那条主路(用户照样能问答)
            log.warn("[rag] 关键词召回失败,按「没有命中」处理: {}", e.getMessage());
            return List.of();
        }
        if (hits.isEmpty()) {
            return List.of();
        }

        // ⚠️ 排序在 Java 里做:SQL 那边要按「命中了几个关键词」排序的话,
        //    每个关键词都得在 ORDER BY 里再写一遍 CASE WHEN,占位符的顺序也跟着变 ——
        //    那种 SQL 特别容易写错,而且错了不报错,只是排序不对。
        List<Document> sorted = new ArrayList<>(hits);
        sorted.sort((a, b) -> {
            int byMatched = Integer.compare(matchedTerms(b, terms), matchedTerms(a, terms));
            if (byMatched != 0) {
                return byMatched;
            }
            // 命中数一样 → 短的块排前面(信息更集中,给模型更省 token)
            return Integer.compare(a.getText().length(), b.getText().length());
        });
        return sorted;
    }

    /** 块里命中了几个关键词 */
    private static int matchedTerms(Document document, List<String> terms) {
        String content = document.getText();
        if (content == null) {
            return 0;
        }
        String lower = content.toLowerCase(Locale.ROOT);
        int matched = 0;
        for (String term : terms) {
            if (lower.contains(term.toLowerCase(Locale.ROOT))) {
                matched++;
            }
        }
        return matched;
    }

    /** 元数据 JSON → Map;解析不了就当空(别让一条脏数据把整次检索搞挂) */
    private static Map<String, Object> parseMetadata(String json) {
        if (json == null || json.isBlank()) {
            return Map.of();
        }
        try {
            return JsonUtil.parseMap(json, String.class, Object.class);
        } catch (RuntimeException e) {
            return Map.of();
        }
    }
}
