-- =====================================================================================
--  04 · 部署校验
--  目标库：PostgreSQL 17 + pgvector，库名 robot
--
--  部署完成后跑这个文件，逐条看结果是否符合预期
--  说明：本文件只含 SELECT（外加最后一个自检块），随便执行
-- =====================================================================================


-- -------------------------------------------------------------------------------------
-- ① 表清单：应该是 8 张表（6 张原有 + 分片上传新增 2 张）
--    ⚠️ t_kg_document 是早期设计遗留的表，应用代码里没有任何地方引用它，
--       不属于本部署包的结构，别把它算进来。
-- -------------------------------------------------------------------------------------
SELECT table_name, table_type
FROM information_schema.tables
WHERE table_schema = 'public'
  AND table_name IN ('t_ai_model', 't_chat', 't_chat_message',
                     't_ai_cs_knowledge_base',
                     't_ai_customer_service_md_storage', 't_vector_store',
                     't_ai_customer_service_file_storage', 't_file_chunk_info')
ORDER BY table_name;


-- -------------------------------------------------------------------------------------
-- ② 扩展清单：vector 必须存在（hstore / uuid-ossp 也应存在）
-- -------------------------------------------------------------------------------------
SELECT extname, extversion FROM pg_extension ORDER BY extname;


-- -------------------------------------------------------------------------------------
-- ③ 索引清单
-- -------------------------------------------------------------------------------------
SELECT tablename, indexname, indexdef
FROM pg_indexes
WHERE schemaname = 'public'
ORDER BY tablename, indexname;


-- -------------------------------------------------------------------------------------
-- ④ 外键清单：确认级联删除生效
--    t_chat_message.chat_uuid        → t_chat.uuid               ON DELETE CASCADE
--    md_storage.kb_id                → t_ai_cs_knowledge_base.id ON DELETE SET NULL
--    file_storage.kb_id              → t_ai_cs_knowledge_base.id ON DELETE SET NULL
--    file_storage.md_storage_id      → md_storage.id             ON DELETE SET NULL
--    t_file_chunk_info.file_id       → file_storage.id           ON DELETE CASCADE
--
--    ⚠️ t_vector_store 上【没有】外键：那张表是 Spring AI 的 PgVectorStore 建的，
--       挂不上我们的外键。删知识库文件时向量由应用侧按 metadata->>'mdStorageId' 清理。
-- -------------------------------------------------------------------------------------
SELECT
    tc.table_name              AS "子表",
    kcu.column_name            AS "外键列",
    ccu.table_name             AS "父表",
    ccu.column_name            AS "父表列",
    rc.update_rule             AS "更新时",
    rc.delete_rule             AS "删除时"
FROM information_schema.table_constraints tc
JOIN information_schema.key_column_usage kcu
    ON tc.constraint_name = kcu.constraint_name AND tc.table_schema = kcu.table_schema
JOIN information_schema.constraint_column_usage ccu
    ON ccu.constraint_name = tc.constraint_name AND ccu.table_schema = tc.table_schema
JOIN information_schema.referential_constraints rc
    ON rc.constraint_name = tc.constraint_name AND rc.constraint_schema = tc.table_schema
WHERE tc.constraint_type = 'FOREIGN KEY'
  AND tc.table_schema = 'public'
ORDER BY 1;


-- -------------------------------------------------------------------------------------
-- ⑤ 向量列维度确认：应该显示 vector(1024)
--    如果你改了维度，这里会同步变化 —— 一定要和 embedding 模型对上
-- -------------------------------------------------------------------------------------
SELECT a.attname                                  AS "列名",
       format_type(a.atttypid, a.atttypmod)        AS "类型",
       t.typname                                  AS "基础类型"
FROM pg_attribute a
JOIN pg_class c     ON c.oid = a.attrelid
JOIN pg_type t      ON t.oid = a.atttypid
WHERE c.relname = 't_vector_store'
  AND a.attname = 'embedding'
  AND a.attnum > 0
  AND NOT a.attisdropped;


-- -------------------------------------------------------------------------------------
-- ⑤b 向量表结构核对：必须只有 4 列，且没有多余的 NOT NULL 列
--     ⚠️ 这张表由 Spring AI 的 PgVectorStore 负责写入（INSERT 只碰 id/content/metadata/embedding）。
--        多建一列 NOT NULL 且没默认值，框架第一次写向量就会失败
--        （null value in column "md_storage_id" violates not-null constraint）。
--     本条查到的列名应当恰好是：id / content / metadata / embedding
-- -------------------------------------------------------------------------------------
SELECT ordinal_position AS "序号",
       column_name       AS "列名",
       data_type         AS "类型",
       is_nullable       AS "可空"
FROM information_schema.columns
WHERE table_schema = 'public'
  AND table_name = 't_vector_store'
ORDER BY ordinal_position;


-- -------------------------------------------------------------------------------------
-- ⑥ 触发器清单：确认 update_time 自动维护已挂上
-- -------------------------------------------------------------------------------------
SELECT c.relname AS "表名", t.tgname AS "触发器名", t.tgenabled AS "启用"
FROM pg_trigger t
JOIN pg_class c ON c.oid = t.tgrelid
WHERE NOT t.tgisinternal
  AND c.relname IN ('t_chat', 't_ai_model', 't_ai_cs_knowledge_base',
                    't_ai_customer_service_md_storage',
                    't_ai_customer_service_file_storage')
ORDER BY 1, 2;


-- -------------------------------------------------------------------------------------
-- ⑥b 分片上传相关校验：唯一索引 + 秒传索引 + file_md5 列
--      这三条少了任一条，功能会静默失效（不会报错，只是秒传/防重不生效）
-- -------------------------------------------------------------------------------------
-- · uk_file_storage_active_md5  同一文件同一知识库的【在途会话唯一】闸门
-- · idx_md_storage_md5_kb       秒传查询索引
-- · md_storage.file_md5         秒传标识列
SELECT c.relname                          AS "表名",
       a.attname                          AS "列名",
       format_type(a.atttypid, a.atttypmod) AS "类型"
FROM pg_attribute a
JOIN pg_class c ON c.oid = a.attrelid
WHERE c.relname IN ('t_ai_customer_service_file_storage',
                    't_ai_customer_service_md_storage')
  AND a.attname IN ('file_md5', 'upload_id', 'uploaded_chunks', 'total_chunks',
                    'chunk_size', 'expire_time', 'md_storage_id')
  AND a.attnum > 0
  AND NOT a.attisdropped
ORDER BY 1, 2;

SELECT tablename, indexname, indexdef
FROM pg_indexes
WHERE schemaname = 'public'
  AND indexname IN ('uk_file_storage_upload_id', 'uk_file_storage_active_md5',
                    'idx_file_storage_md5', 'idx_file_chunk_file_id',
                    'idx_md_storage_md5_kb')
ORDER BY indexname;


-- -------------------------------------------------------------------------------------
-- ⑦ 数据行数
-- -------------------------------------------------------------------------------------
SELECT 't_ai_model'                        AS "表名", COUNT(*) AS "行数" FROM t_ai_model
UNION ALL SELECT 't_ai_cs_knowledge_base',            COUNT(*) FROM t_ai_cs_knowledge_base
UNION ALL SELECT 't_chat',                            COUNT(*) FROM t_chat
UNION ALL SELECT 't_chat_message',                    COUNT(*) FROM t_chat_message
UNION ALL SELECT 't_ai_customer_service_md_storage',  COUNT(*) FROM t_ai_customer_service_md_storage
UNION ALL SELECT 't_vector_store',                    COUNT(*) FROM t_vector_store
UNION ALL SELECT 't_ai_customer_service_file_storage', COUNT(*) FROM t_ai_customer_service_file_storage
UNION ALL SELECT 't_file_chunk_info',                 COUNT(*) FROM t_file_chunk_info
ORDER BY 1;


-- -------------------------------------------------------------------------------------
-- ⑦b 向量元数据抽样：看一条真实向量长什么样
--     metadata 里应该能看到这些键（键名见 support/KnowledgeMetadata）：
--       mdStorageId / originalFileName / chunkIndex / heading / kbId /
--       embeddingModel / tokenCount
--     ⚠️ mdStorageId / kbId 存的是【数字】，不是字符串
-- -------------------------------------------------------------------------------------
SELECT id,
       left(content, 40) AS "内容片段",
       metadata,
       vector_dims(embedding) AS "向量维度"
FROM t_vector_store
ORDER BY id
LIMIT 3;


-- -------------------------------------------------------------------------------------
-- ⑧ 端到端自检：建对话 → 写消息 → 级联删除 → 确认消息也被清掉
--    跑完不留任何数据
-- -------------------------------------------------------------------------------------
DO $$
DECLARE
    v_uuid TEXT;
    v_cnt  INT;
BEGIN
    INSERT INTO t_chat (user_id, summary, scene)
    VALUES (1, '【自检】临时对话', 'chat')
    RETURNING uuid INTO v_uuid;

    INSERT INTO t_chat_message (chat_uuid, role, content)
    VALUES (v_uuid, 'user', '自检提问');

    INSERT INTO t_chat_message (chat_uuid, role, content, model, status)
    VALUES (v_uuid, 'assistant', '自检回答', 'deepseek-chat', 'completed');

    SELECT COUNT(*) INTO v_cnt FROM t_chat_message WHERE chat_uuid = v_uuid;
    RAISE NOTICE '自检通过：对话 % 下共 % 条消息', v_uuid, v_cnt;

    DELETE FROM t_chat WHERE uuid = v_uuid;

    SELECT COUNT(*) INTO v_cnt FROM t_chat_message WHERE chat_uuid = v_uuid;
    IF v_cnt = 0 THEN
        RAISE NOTICE '自检通过：级联删除正常，消息已随对话一并清除';
    ELSE
        RAISE WARNING '自检失败：级联删除未生效，仍残留 % 条消息', v_cnt;
    END IF;
END;
$$;
