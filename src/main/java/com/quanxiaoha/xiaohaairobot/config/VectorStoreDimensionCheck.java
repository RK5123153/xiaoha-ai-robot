package com.quanxiaoha.xiaohaairobot.config;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

import javax.sql.DataSource;

/**
 * 启动期自检:核对 {@code t_vector_store.embedding} 列的真实维度 和
 * {@code app.customer-service.embedding.dimensions} 配置的维度是不是一致。
 *
 * <p>⚠️ <b>为什么要在启动期就炸</b>:维度对不上时,插入向量会报
 * {@code ERROR: expected 1536 dimensions, not 1024}。
 * 那句话要等到<b>第一份文件真的去向量化</b>时才冒出来 —— 那时候可能已经过了好几天,
 * 运营传了文件、状态卡在「向量化中」、前端只显示一句「处理失败」,没人知道是维度对不上。
 *
 * <p>所以这里在启动时就把两边的数摆在一起比,对不上直接让应用起不来,
 * 错误信息里直接写清楚「该改哪个」。
 *
 * <p>⚠️ <b>表不存在 / 没装 pgvector 时只记 WARN 不拦启动</b>:
 * 这个检查是「锦上添花」,不是「缺了就不能跑」——
 * 没用到 RAG 的部署(比如只跑聊天)不该被它拦住。
 */
@Component
public class VectorStoreDimensionCheck {

    private static final Logger log = LoggerFactory.getLogger(VectorStoreDimensionCheck.class);

    /** 配置里声明的维度 */
    private final int expected;

    public VectorStoreDimensionCheck(DataSource dataSource, CustomerServiceProperties properties) {
        this.expected = properties.getEmbedding().getDimensions();
        check(dataSource);
    }

    private void check(DataSource dataSource) {
        String typeName;
        try {
            JdbcTemplate jdbc = new JdbcTemplate(dataSource);
            typeName = jdbc.queryForObject("""
                    SELECT format_type(atttypid, atttypmod)
                      FROM pg_attribute
                     WHERE attrelid = 't_vector_store'::regclass
                       AND attname = 'embedding'
                       AND attnum > 0
                       AND NOT attisdropped
                    """, String.class);
            if (typeName == null) {
                log.warn("[vector-check] 找不到 t_vector_store.embedding 列,跳过维度核对");
                return;
            }
        } catch (RuntimeException e) {
            // ⚠️ 表不存在 / 没装 pgvector / 没权限 —— 都不该拦启动
            log.warn("[vector-check] 维度核对跳过({})", e.getMessage());
            return;
        }

        // ⚠️ 用 format_type 的结果解析,别直接读 atttypmod:
        //    pgvector 的 typmod 存的就是维度本身(不像 varchar 是「长度 + 4」)——
        //    当成 varchar 那样减 4 会算出 1532 这种鬼数字。
        int dimension = parseDimension(typeName);
        if (dimension < 0) {
            log.warn("[vector-check] 认不出列类型({}),跳过维度核对", typeName);
            return;
        }
        if (dimension != expected) {
            throw new IllegalStateException(String.format(
                    "向量维度对不上:配置 app.customer-service.embedding.dimensions = %d,"
                            + "但数据库 t_vector_store.embedding 列是 %s。%n"
                            + "改法二选一:%n"
                            + "  1) 把配置改成 %d(embedding 模型不变);%n"
                            + "  2) 把列改成 vector(%d):ALTER TABLE t_vector_store "
                            + "ALTER COLUMN embedding TYPE vector(%d);%n"
                            + "改列之前记得先把已有的向量删掉(维度不一样的向量没法共存)。",
                    expected, typeName, dimension, expected, expected));
        }
        log.info("[vector-check] 向量维度核对通过:配置 {} = 数据库 {}", expected, typeName);
    }

    /**
     * 从列类型文本里解析维度 —— {@code vector(1536)} → 1536。
     *
     * @param typeName format_type 的结果
     * @return 维度;解析不出来返回 -1
     */
    private static int parseDimension(String typeName) {
        int open = typeName.indexOf('(');
        int close = typeName.lastIndexOf(')');
        if (open < 0 || close <= open) {
            return -1;
        }
        try {
            return Integer.parseInt(typeName.substring(open + 1, close).trim());
        } catch (NumberFormatException e) {
            return -1;
        }
    }
}
