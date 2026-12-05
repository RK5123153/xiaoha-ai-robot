-- =====================================================================================
--  90 · 业务 SQL 演示 + Mapper 参考
--  目标库: PostgreSQL 17 + pgvector，库名 robot
--  执行方式: psql -d robot -f 90_biz_queries.sql
--
--  ✅ 本文件【零参数】整份可直接执行，不会再弹「形参」对话框
--     （所有 ? / :name 占位符都已改成子查询或内置随机向量生成）
--
--  ⚠️ 副作用提示：执行后库里会真的写入演示数据（1 个对话、2 条消息、1 个文件、1 条向量）
--     跑完想清干净 → 执行 ../00_reset.sql（会连表一起删）
--
--  ⚠️ 向量表只有 4 列（id / content / metadata / embedding），与 02_schema.sql 第 6 节一致：
--     业务信息（文件 ID、块序号、文件名、知识库）全在 metadata 这个 JSON 里，
--     按别的列数插是插不进去的。
--
--  第一部分  聊天机器人                —— 对应 t_chat / t_chat_message / t_ai_model
--  第二部分  AI 智能客服（RAG）          —— 对应 md_storage / t_vector_store
--  文末      MyBatis-Plus 参数化写法模板（全部注释，不会被执行）
-- =====================================================================================


-- =====================================================================================
--  第一部分 · 聊天机器人
-- =====================================================================================

-- -------------------------------------------------------------------------------------
-- ① 【开启新对话】
--    先建对话拿到 uuid，前端后续每次提问都带上这个 uuid
-- -------------------------------------------------------------------------------------
INSERT INTO t_chat (user_id, scene, model, web_search)
VALUES (1, 'chat', 'deepseek-chat', FALSE)
RETURNING id, uuid, model, web_search, create_time;

-- -------------------------------------------------------------------------------------
-- ② 【左侧栏】历史对话列表（最近 50 条，按最后活跃时间倒序）
-- -------------------------------------------------------------------------------------
SELECT uuid, summary, model, web_search, message_count, update_time
FROM t_chat
WHERE user_id = 1
  AND scene = 'chat'
  AND deleted = FALSE
ORDER BY update_time DESC
LIMIT 50;

-- -------------------------------------------------------------------------------------
-- ③ 【加载历史消息】恢复聊天界面
--    用 id 排序而非 create_time，避免同秒写入的多条消息乱序
-- -------------------------------------------------------------------------------------
SELECT id, role, content, model, web_search, reasoning, status, token_count, create_time
FROM t_chat_message
WHERE chat_uuid = (SELECT uuid FROM t_chat ORDER BY create_time DESC, id DESC LIMIT 1)
ORDER BY id ASC;

-- -------------------------------------------------------------------------------------
-- ④ 【写入用户提问】
-- -------------------------------------------------------------------------------------
INSERT INTO t_chat_message (chat_uuid, role, content)
SELECT uuid, 'user', '你好，请问你能帮我做什么？'
FROM (SELECT uuid FROM t_chat ORDER BY create_time DESC, id DESC LIMIT 1) t;

-- -------------------------------------------------------------------------------------
-- ⑤ 【写入 AI 回答】
--    SSE 流渲染期间不落库，等完整收完再写入，避免库里留半截内容
-- -------------------------------------------------------------------------------------
INSERT INTO t_chat_message (chat_uuid, role, content, model, web_search, reasoning, status, token_count)
SELECT uuid, 'assistant', '这是 AI 的完整回答内容', 'deepseek-chat', FALSE, NULL, 'completed', 128
FROM (SELECT uuid FROM t_chat ORDER BY create_time DESC, id DESC LIMIT 1) t;

-- -------------------------------------------------------------------------------------
-- ⑥ 【回写对话摘要】用首条用户提问截断生成
--    update_time 由触发器自动维护，不用显式赋值
--    注意：LEFT() 按【字符】截断，不是字节，中文不会截成乱码
-- -------------------------------------------------------------------------------------
UPDATE t_chat
SET summary = LEFT('你好，请问你能帮我做什么？', 60)
WHERE uuid = (SELECT uuid FROM t_chat ORDER BY create_time DESC, id DESC LIMIT 1);

-- -------------------------------------------------------------------------------------
-- ⑦ 【右侧栏】切换模型 / 勾选联网搜索（操作即时回写）
-- -------------------------------------------------------------------------------------
UPDATE t_chat
SET model = 'deepseek-reasoner',
    web_search = TRUE
WHERE uuid = (SELECT uuid FROM t_chat ORDER BY create_time DESC, id DESC LIMIT 1);

-- -------------------------------------------------------------------------------------
-- ⑧ 【右侧栏】前端模型下拉框数据源
-- -------------------------------------------------------------------------------------
SELECT code, name, provider, description, web_search
FROM t_ai_model
WHERE enabled = TRUE
ORDER BY sort_no ASC, id ASC;

-- -------------------------------------------------------------------------------------
-- ⑨ 【软删除对话】
--    软删除只打标记，消息行仍保留在物理表中
-- -------------------------------------------------------------------------------------
UPDATE t_chat
SET deleted = TRUE,
    deleted_time = CURRENT_TIMESTAMP
WHERE uuid = (SELECT uuid FROM t_chat ORDER BY create_time DESC, id DESC LIMIT 1);

-- -------------------------------------------------------------------------------------
-- ⑩ 【物理清理】彻底删除对话及其消息（消息由外键 CASCADE 自动删）
-- -------------------------------------------------------------------------------------
-- DELETE FROM t_chat
-- WHERE uuid = (SELECT uuid FROM t_chat ORDER BY create_time DESC, id DESC LIMIT 1);

-- -------------------------------------------------------------------------------------
-- ⑪ 【会话统计】消息条数与 token 消耗
-- -------------------------------------------------------------------------------------
SELECT c.uuid, c.summary, c.model,
       COUNT(m.id)                     AS message_count,
       COALESCE(SUM(m.token_count), 0) AS total_tokens
FROM t_chat c
LEFT JOIN t_chat_message m ON m.chat_uuid = c.uuid
WHERE c.uuid = (SELECT uuid FROM t_chat ORDER BY create_time DESC, id DESC LIMIT 1)
GROUP BY c.uuid, c.summary, c.model;


-- =====================================================================================
--  第二部分 · AI 智能客服（RAG）
--
--  对应的 5 个接口：
--    ① 文件上传 → ⑫ 上传入库 + 异步向量化（⑬⑭⑮⑯⑰）
--    ② RAG 聊天 SSE → ㉑ 向量检索
--    ③ 文件分页查询 → ⑱
--    ④ 修改备注 → ⑲
--    ⑤ 删除文件 → ⑳（向量由外键级联删除）
-- =====================================================================================

-- -------------------------------------------------------------------------------------
-- ⑫ 【文件上传接口】落库
--     接口先存文件、再写一行 status=0（待处理），立刻返回给前端
--     向量化放异步线程做，不阻塞接口响应
-- -------------------------------------------------------------------------------------
INSERT INTO t_ai_customer_service_md_storage
    (original_file_name, new_file_name, file_path, file_size, file_hash, status, remark, kb_id, user_id)
VALUES
    ('常见问题.md',
     '常见问题_20251127_a1b2c3.md',
     '/opt/robot/knowledge/常见问题_20251127_a1b2c3.md',
     20480,
     'a1b2c3d4e5f6a1b2c3d4e5f6a1b2c3d4e5f6a1b2c3d4e5f6a1b2c3d4e5f6a1b2',
     0,
     '课程咨询常见问题',
     (SELECT id FROM t_ai_cs_knowledge_base WHERE code = 'default'),
     1)
RETURNING id, original_file_name, new_file_name, status, create_time;

-- -------------------------------------------------------------------------------------
-- ⑬ 【异步线程】领取待处理任务
--     FOR UPDATE SKIP LOCKED：多实例并发时同一条任务不会被两个线程同时领走
-- -------------------------------------------------------------------------------------
SELECT id, original_file_name, new_file_name, file_path
FROM t_ai_customer_service_md_storage
WHERE status = 0
  AND deleted = FALSE
ORDER BY id
LIMIT 5
FOR UPDATE SKIP LOCKED;

-- -------------------------------------------------------------------------------------
-- ⑭ 【异步线程】标记「向量化中」，防止重复消费
-- -------------------------------------------------------------------------------------
UPDATE t_ai_customer_service_md_storage
SET status = 1,
    embedding_model = 'text-embedding-v3'
WHERE id = (SELECT id FROM t_ai_customer_service_md_storage WHERE status = 0 ORDER BY id LIMIT 1)
RETURNING id, status, embedding_model;

-- -------------------------------------------------------------------------------------
-- ⑮ 【异步线程】写入向量（每个 chunk 一条）
--     真实场景：CAST(:embeddingVector AS vector)，由 embedding 接口返回
--     演示场景：用随机数生成 1024 维向量，格式与真实向量完全一致，无需任何参数
-- -------------------------------------------------------------------------------------
INSERT INTO t_vector_store (id, content, metadata, embedding)
SELECT gen_random_uuid(),
       '实战专栏是视频讲解的吗？',
       json_build_object(
           'mdStorageId',       m.id,
           'originalFileName',  m.original_file_name,
           'chunkIndex',        0,
           'heading',           '课程形式',
           'kbId',              m.kb_id,
           'embeddingModel',    'text-embedding-v3',
           'tokenCount',        18
       ),
       (SELECT '[' || string_agg(random()::text, ',') || ']' FROM generate_series(1, 1024))::vector
FROM t_ai_customer_service_md_storage m
ORDER BY m.id DESC
LIMIT 1;
-- ⚠️ 向量表只有 4 列（id / content / metadata / embedding），业务信息全在 metadata 里。
--    键名见 support/KnowledgeMetadata；mdStorageId、kbId 存的是【数字】不是字符串。
--    按别的列数插（比如多出 md_storage_id / chunk_index / embedding_model / token_count）
--    是插不进去的。

-- -------------------------------------------------------------------------------------
-- ⑯ 【异步线程】标记「已完成」并回写统计
-- -------------------------------------------------------------------------------------
UPDATE t_ai_customer_service_md_storage
SET status = 2,
    chunk_count = 1,
    vector_count = (SELECT COUNT(*) FROM t_vector_store v
                    WHERE v.metadata->>'mdStorageId' = t_ai_customer_service_md_storage.id::text),
    error_msg = NULL
WHERE id = (SELECT id FROM t_ai_customer_service_md_storage ORDER BY id DESC LIMIT 1);

-- -------------------------------------------------------------------------------------
-- ⑰ 【异步线程】失败兜底：标记「失败」并记录原因
--     （演示用，会把刚才那条置为失败；真实场景由 catch 块触发）
-- -------------------------------------------------------------------------------------
-- UPDATE t_ai_customer_service_md_storage
-- SET status = 3,
--     error_msg = LEFT('向量化失败：embedding 接口返回 401，API Key 无效', 500)
-- WHERE id = (SELECT id FROM t_ai_customer_service_md_storage WHERE status = 1 ORDER BY id DESC LIMIT 1);

-- -------------------------------------------------------------------------------------
-- ⑱ 【文件管理】分页查询
--     status = 0 待处理 / 1 向量化中 / 2 已完成 / 3 失败
-- -------------------------------------------------------------------------------------
SELECT id, original_file_name, new_file_name, file_size, status,
       remark, chunk_count, vector_count, error_msg, create_time, update_time
FROM t_ai_customer_service_md_storage
WHERE deleted = FALSE
ORDER BY create_time DESC
LIMIT 20 OFFSET 0;

-- -------------------------------------------------------------------------------------
-- ⑲ 【文件管理】修改备注
-- -------------------------------------------------------------------------------------
UPDATE t_ai_customer_service_md_storage
SET remark = '课程咨询常见问题（2025-11 补充了退款政策）'
WHERE id = (SELECT id FROM t_ai_customer_service_md_storage ORDER BY id DESC LIMIT 1);

-- -------------------------------------------------------------------------------------
-- ⑳ 【文件管理】删除文件
--     ⚠️ 向量【不会】自动级联删除：t_vector_store 是框架建的表，挂不上我们的外键。
--        真实代码里由应用侧按 metadata->>'mdStorageId' 清理（CustomerServiceImpl#deleteFile）。
--        演示脚本里手动做这两步。
-- -------------------------------------------------------------------------------------
-- DELETE FROM t_vector_store
-- WHERE metadata->>'mdStorageId' = (SELECT id::text FROM t_ai_customer_service_md_storage ORDER BY id DESC LIMIT 1);
--
-- DELETE FROM t_ai_customer_service_md_storage
-- WHERE id = (SELECT id FROM t_ai_customer_service_md_storage ORDER BY id DESC LIMIT 1);

-- 验证：删除后该文件下的向量条数应为 0
-- SELECT COUNT(*) FROM t_vector_store
-- WHERE metadata->>'mdStorageId' = (SELECT id::text FROM t_ai_customer_service_md_storage ORDER BY id DESC LIMIT 1);

-- -------------------------------------------------------------------------------------
-- ㉑ 【RAG 聊天接口】向量检索 top-k
--     <=> 是余弦距离（越小越相似），配合 ORDER BY ASC + LIMIT 取 top-k
--     检索结果拼进 prompt，作为「知识库内容」喂给大模型
--
--     演示：直接拿库里已存的那条向量当查询向量 → 它自己排第一（distance=0）
--     真实：CAST(:queryVector AS vector)，由 embedding 接口算出来
-- -------------------------------------------------------------------------------------
WITH q AS (SELECT embedding AS vec FROM t_vector_store ORDER BY id LIMIT 1)
SELECT v.id,
       v.content,
       v.metadata,
       v.embedding <=> q.vec AS distance
FROM t_vector_store v, q
ORDER BY v.embedding <=> q.vec
LIMIT 5;

-- 带知识库过滤 + 只检索已完成向量化的文件
-- WITH q AS (SELECT CAST(? AS vector) AS vec)
-- SELECT v.id, v.content, v.metadata, v.embedding <=> q.vec AS distance
-- FROM t_vector_store v
-- JOIN t_ai_customer_service_md_storage m ON (v.metadata->>'mdStorageId') = m.id::text
-- CROSS JOIN q
-- WHERE m.status = 2 AND m.deleted = FALSE AND m.kb_id = ?
-- ORDER BY v.embedding <=> q.vec
-- LIMIT 5;

-- -------------------------------------------------------------------------------------
-- ㉒ 知识库 / 文件 / 向量 统计看板
-- -------------------------------------------------------------------------------------
SELECT m.id,
       m.original_file_name,
       m.status,
       m.chunk_count,
       COUNT(v.id) AS real_vector_count
FROM t_ai_customer_service_md_storage m
LEFT JOIN t_vector_store v ON (v.metadata->>'mdStorageId') = m.id::text
WHERE m.deleted = FALSE
GROUP BY m.id, m.original_file_name, m.status, m.chunk_count
ORDER BY m.id DESC;


-- =====================================================================================
--  服务端参数化写法（MyBatis-Plus / MyBatis 参考）
--  把上面各语句中的「当前对话」子查询换成 #{} 占位符即可
--  本段全部注释，不会被执行
-- =====================================================================================
--
--  开启新对话
--  INSERT INTO t_chat (user_id, scene, model, web_search)
--  VALUES (#{userId}, #{scene}, #{model}, #{webSearch})
--  RETURNING id, uuid, model, web_search, create_time;
--
--  左侧栏历史列表
--  SELECT uuid, summary, model, web_search, message_count, update_time
--  FROM t_chat
--  WHERE user_id = #{userId} AND scene = #{scene} AND deleted = FALSE
--  ORDER BY update_time DESC
--  LIMIT #{limit};
--
--  加载历史消息
--  SELECT id, role, content, model, web_search, reasoning, status, token_count, create_time
--  FROM t_chat_message
--  WHERE chat_uuid = #{chatUuid}
--  ORDER BY id ASC;
--
--  写入用户消息
--  INSERT INTO t_chat_message (chat_uuid, role, content)
--  VALUES (#{chatUuid}, 'user', #{content});
--
--  写入 AI 回答（SSE 结束后调用）
--  INSERT INTO t_chat_message (chat_uuid, role, content, model, web_search, reasoning, status, token_count)
--  VALUES (#{chatUuid}, 'assistant', #{content}, #{model}, #{webSearch}, #{reasoning}, 'completed', #{tokenCount});
--
--  回写摘要
--  UPDATE t_chat SET summary = LEFT(#{summary}, 60) WHERE uuid = #{chatUuid};
--
--  切换模型 / 联网搜索
--  UPDATE t_chat SET model = #{model}, web_search = #{webSearch} WHERE uuid = #{chatUuid};
--
--  文件上传落库
--  INSERT INTO t_ai_customer_service_md_storage
--      (original_file_name, new_file_name, file_path, file_size, file_hash, status, remark, kb_id, user_id)
--  VALUES (#{originalFileName}, #{newFileName}, #{filePath}, #{fileSize}, #{fileHash}, 0, #{remark}, #{kbId}, #{userId});
--
--  领取待向量化任务
--  SELECT id, original_file_name, new_file_name, file_path
--  FROM t_ai_customer_service_md_storage
--  WHERE status = 0 AND deleted = FALSE
--  ORDER BY id LIMIT #{batchSize}
--  FOR UPDATE SKIP LOCKED;
--
--  批量写入向量（⚠️ 只有 4 列，业务信息全塞在 metadata 里）
--  INSERT INTO t_vector_store (id, content, metadata, embedding)
--  VALUES (#{id}, #{content}, CAST(#{metadata} AS json),
--          CAST(#{embedding} AS vector));
--
--  更新处理状态
--  UPDATE t_ai_customer_service_md_storage
--  SET status = #{status}, chunk_count = #{chunkCount}, vector_count = #{vectorCount},
--      error_msg = #{errorMsg}, embedding_model = #{embeddingModel}
--  WHERE id = #{id};
--
--  文件分页
--  SELECT id, original_file_name, new_file_name, file_size, status, remark,
--         chunk_count, vector_count, error_msg, create_time, update_time
--  FROM t_ai_customer_service_md_storage
--  WHERE deleted = FALSE AND status = #{status}
--  ORDER BY create_time DESC
--  LIMIT #{limit} OFFSET #{offset};
--
--  修改备注
--  UPDATE t_ai_customer_service_md_storage SET remark = #{remark} WHERE id = #{id};
--
--  删除文件（⚠️ 向量不自动级联，要自己按 metadata 清）
--  DELETE FROM t_vector_store WHERE metadata->>'mdStorageId' = #{id}::text;
--  DELETE FROM t_ai_customer_service_md_storage WHERE id = #{id};
--
--  RAG 检索 top-k
--  WITH q AS (SELECT CAST(#{queryVector} AS vector) AS vec)
--  SELECT v.id, v.content, v.metadata,
--         v.embedding <=> q.vec AS distance
--  FROM t_vector_store v CROSS JOIN q
--  ORDER BY v.embedding <=> q.vec
--  LIMIT #{topK};
