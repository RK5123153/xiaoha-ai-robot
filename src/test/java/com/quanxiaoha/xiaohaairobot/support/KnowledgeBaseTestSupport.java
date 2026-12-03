package com.quanxiaoha.xiaohaairobot.support;

import com.quanxiaoha.xiaohaairobot.MybatisTestSupport;
import org.springframework.jdbc.core.JdbcTemplate;

import java.util.UUID;

/**
 * 测试用的知识库工具 —— 造知识库、查默认知识库。
 *
 * <p>⚠️ <b>为什么需要造</b>:开发库里默认只有「默认知识库」这一行
 * ({@code code = 'default'}),而「多知识库隔离」这类用例要的是<b>两个不同的库</b>。
 * 而且文件表上的 {@code kb_id} 有外键指着知识库表 ——
 * 拿一个不存在的 ID 插文件,会直接撞外键约束,插不进去。
 *
 * <p>⚠️ <b>造出来的行要自己清掉</b>:知识库行留着,下次跑同一个用例就会撞上
 * {@code code} 的唯一约束(或者更糟 —— 撞上了还能过,只是用错了库)。
 */
public final class KnowledgeBaseTestSupport {

    private KnowledgeBaseTestSupport() {
    }

    /**
     * 造一个知识库。
     *
     * @param code 知识库编码(每个用例用不一样的,免得撞车)
     * @param name 知识库名称
     * @return 新建的知识库 ID
     */
    public static Long create(String code, String name) {
        JdbcTemplate jdbc = new JdbcTemplate(MybatisTestSupport.dataSource());
        jdbc.update("""
                INSERT INTO t_ai_cs_knowledge_base (code, name, description, embedding_model, enabled)
                VALUES (?, ?, ?, ?, true)
                """, code, name, "测试用", "stub-model");
        return jdbc.queryForObject(
                "SELECT id FROM t_ai_cs_knowledge_base WHERE code = ?", Long.class, code);
    }

    /**
     * 造一个「一次性」的知识库 —— 编码带随机后缀,不会和别的用例撞车。
     *
     * @param name 知识库名称
     * @return 新建的知识库 ID
     */
    public static Long createTemporary(String name) {
        return create("test-kb-" + UUID.randomUUID(), name);
    }

    /**
     * 删掉一个知识库 —— 测试收尾时用。
     *
     * ⚠️ <b>先删文件再删知识库</b>:文件表上的 {@code kb_id} 外键是
     * {@code ON DELETE SET NULL} —— 直接删知识库,那些文件的归属会被置空,
     * 下次跑用例就会拿到「没归属」的文件,断言就不准了。
     *
     * @param kbId 知识库 ID
     */
    public static void delete(Long kbId) {
        JdbcTemplate jdbc = new JdbcTemplate(MybatisTestSupport.dataSource());
        jdbc.update("DELETE FROM t_ai_customer_service_md_storage WHERE kb_id = ?", kbId);
        jdbc.update("DELETE FROM t_ai_customer_service_file_storage WHERE kb_id = ?", kbId);
        jdbc.update("DELETE FROM t_ai_cs_knowledge_base WHERE id = ?", kbId);
    }

    /**
     * 默认知识库的 ID(库里 {@code code = 'default'} 那行)。
     *
     * @return 默认知识库 ID;库里没有这一行时返回 null
     */
    public static Long defaultKbId() {
        JdbcTemplate jdbc = new JdbcTemplate(MybatisTestSupport.dataSource());
        return jdbc.queryForObject(
                "SELECT id FROM t_ai_cs_knowledge_base WHERE code = 'default' LIMIT 1", Long.class);
    }
}
