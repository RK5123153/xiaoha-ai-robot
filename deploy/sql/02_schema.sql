-- =====================================================================================
--  02 · 数据库结构：全部业务表
--  目标库：PostgreSQL 17 + pgvector，库名 robot
--
--  执行前置：01_extensions.sql 已启用 vector 扩展
--  执行方式：psql -d robot -f 02_schema.sql（DataGrip 里打开本文件 → Ctrl+Shift+A 也行）
--
--  ┌──────────────────────────── 表清单 ────────────────────────────┐
--  │ 聊天机器人                                                    │
--  │   t_ai_model                        AI 大模型目录               │
--  │   t_chat                            聊天对话                   │
--  │   t_chat_message                    聊天消息                   │
--  │ AI 智能客服（RAG）                                              │
--  │   t_ai_cs_knowledge_base            知识库                     │
--  │   t_ai_customer_service_md_storage  知识库文件（向量化状态）   │
--  │   t_ai_customer_service_file_storage 上传会话（分片上传）      │
--  │   t_file_chunk_info                 分片明细                   │
--  │ 向量（RAG 核心）                                              │
--  │   t_vector_store                    向量数据（由框架建，见第 6 节）│
--  └───────────────────────────────────────────────────────────────┘
--
--  ✅ 本文件【全量幂等】：对象都是 CREATE ... IF NOT EXISTS / CREATE OR REPLACE，
--     新服务器直接跑一遍即可；存量库重跑不会动已有表结构
--     （⚠️ 但重跑【不会】给已存在的表补新列 —— 补列走 05_chunk_upload.sql）。
--
--  ── 核对基准（2026-12-05）──────────────────────────────────────────────────────
--  本文件的字段与约束，逐条对过两处：
--    ① 线上库 robot@192.168.100.101 的真实结构（information_schema / pg_indexes 导出）
--    ② 后端实体与枚举（domain/dos/*DO、enums/*StatusEnum、domain/mapper/*Mapper）
--
--  ⚠️⚠️⚠️ 改向量维度前必看 ⚠️⚠️⚠️
--  t_vector_store.embedding 的维度【必须】与 embedding 模型输出维度一致，
--  维度不一致时插入向量直接报错 "expected N dimensions, not M"。
--    · 384   bge-small-zh / all-MiniLM-L6-v2
--    · 768   bge-base-zh / text2vec-base
--    · 1024  bge-m3 / deepseek-embedding / 阿里百炼 text-embedding-v3   ← 本项目默认值
--    · 1536  OpenAI text-embedding-3-small / ada-002 / MiniMax embo-01
--  换模型要同时改三处（缺一个启动就失败）：
--    ① 本文件第 6 节的 vector(1024)
--    ② application.yml → spring.ai.vectorstore.pgvector.dimensions
--    ③ application.yml → app.customer-service.embedding.dimensions
--  后端启动时会核对 ②③ 与库里列的真实维度，对不上直接启动失败并说清楚（VectorStoreDimensionCheck）。
--  ⚠️ 百炼 text-embedding-v3 的 dimensions 只允许 64/128/256/512/768/1024，【没有 1536】。
-- =====================================================================================


-- -------------------------------------------------------------------------------------
-- 0. update_time 自动维护函数
--    业务侧不需要手动 set update_time，任何 UPDATE 都会自动刷新
-- -------------------------------------------------------------------------------------
CREATE OR REPLACE FUNCTION fn_set_update_time() RETURNS TRIGGER AS $$
BEGIN
    NEW.update_time = CURRENT_TIMESTAMP;
    RETURN NEW;
END;
$$ LANGUAGE plpgsql;


-- -------------------------------------------------------------------------------------
-- 1. AI 大模型目录表
--    前端「动态选择模型」下拉框的数据源：新增模型只改数据、不改代码
--    ⚠️ code 是真实模型 ID；provider 必须与 application.yml 的 app.models.<provider> 对上，
--       否则前端列表里根本不会显示它（后端会过滤掉没配 API key 的 provider）
-- -------------------------------------------------------------------------------------
CREATE TABLE IF NOT EXISTS t_ai_model (
    id          BIGSERIAL PRIMARY KEY,
    code        VARCHAR(64)  NOT NULL,                    -- 传给大模型 API 的 model 值
    name        VARCHAR(60)  NOT NULL,                    -- 下拉框展示名称
    provider    VARCHAR(30)  NOT NULL DEFAULT 'deepseek', -- 模型供应商
    description VARCHAR(255),                             -- 模型描述
    web_search  BOOLEAN      NOT NULL DEFAULT FALSE,      -- 该模型是否支持联网搜索
    sort_no     INTEGER      NOT NULL DEFAULT 0,          -- 排序号，越小越靠前
    enabled     BOOLEAN      NOT NULL DEFAULT TRUE,       -- 是否启用
    create_time TIMESTAMPTZ NOT NULL DEFAULT CURRENT_TIMESTAMP,
    update_time TIMESTAMPTZ NOT NULL DEFAULT CURRENT_TIMESTAMP,
    CONSTRAINT uk_ai_model_code UNIQUE (code)
);

COMMENT ON TABLE  t_ai_model IS 'AI大模型目录表';
COMMENT ON COLUMN t_ai_model.code        IS '模型编码，对应大模型API的model参数';
COMMENT ON COLUMN t_ai_model.name        IS '模型展示名称';
COMMENT ON COLUMN t_ai_model.provider    IS '模型供应商，如deepseek、qwen';
COMMENT ON COLUMN t_ai_model.description IS '模型描述';
COMMENT ON COLUMN t_ai_model.web_search  IS '该模型是否支持联网搜索';
COMMENT ON COLUMN t_ai_model.sort_no     IS '前端下拉框排序号，越小越靠前';
COMMENT ON COLUMN t_ai_model.enabled     IS '是否启用，停用后前端不再展示';

CREATE INDEX IF NOT EXISTS idx_ai_model_enabled_sort
    ON t_ai_model (enabled, sort_no, id);

CREATE OR REPLACE TRIGGER trg_ai_model_update_time
    BEFORE UPDATE ON t_ai_model
    FOR EACH ROW EXECUTE FUNCTION fn_set_update_time();


-- -------------------------------------------------------------------------------------
-- 2. 聊天对话表
--    用户点击「开启新对话」时插入一行，UUID 由数据库生成
-- -------------------------------------------------------------------------------------
CREATE TABLE IF NOT EXISTS t_chat (
    id            BIGSERIAL PRIMARY KEY,                           -- 主键，自增
    uuid          VARCHAR(60) NOT NULL DEFAULT gen_random_uuid()::text, -- 对话 UUID，对外暴露
    user_id       BIGINT,                                          -- 所属用户（本项目还没接鉴权，一律留 null）
    scene         VARCHAR(16) NOT NULL DEFAULT 'chat',             -- 场景：chat-普通聊天 customer_service-AI客服
    summary       VARCHAR(60),                                     -- 对话摘要，左侧栏列表标题
    model         VARCHAR(64) NOT NULL DEFAULT 'deepseek-chat',   -- 当前对话使用的模型编码
    web_search    BOOLEAN     NOT NULL DEFAULT FALSE,              -- 是否勾选联网搜索
    message_count INTEGER     NOT NULL DEFAULT 0,                  -- 消息条数
    total_tokens  INTEGER     NOT NULL DEFAULT 0,                  -- 累计 token 消耗
    deleted       BOOLEAN     NOT NULL DEFAULT FALSE,              -- 软删除标记
    deleted_time  TIMESTAMPTZ,                                     -- 软删除时间
    create_time   TIMESTAMPTZ NOT NULL DEFAULT CURRENT_TIMESTAMP,  -- 创建时间
    update_time   TIMESTAMPTZ NOT NULL DEFAULT CURRENT_TIMESTAMP,  -- 最后更新时间（活跃时间）
    CONSTRAINT uk_chat_uuid UNIQUE (uuid)
);

COMMENT ON TABLE  t_chat IS '聊天对话表';
COMMENT ON COLUMN t_chat.id            IS '主键ID，自增唯一标识';
COMMENT ON COLUMN t_chat.uuid          IS '对话UUID，全局唯一标识（对外暴露，难以遍历）';
COMMENT ON COLUMN t_chat.user_id       IS '所属用户ID，用于多用户数据隔离';
COMMENT ON COLUMN t_chat.scene         IS '会话场景：chat-普通聊天，customer_service-AI客服';
COMMENT ON COLUMN t_chat.summary       IS '对话摘要，左侧栏列表展示标题，最大60字符';
COMMENT ON COLUMN t_chat.model         IS '当前对话使用的模型编码，对应 t_ai_model.code';
COMMENT ON COLUMN t_chat.web_search    IS '是否开启联网搜索';
COMMENT ON COLUMN t_chat.message_count IS '该对话下的消息总条数';
COMMENT ON COLUMN t_chat.total_tokens  IS '该对话累计消耗的token数';
COMMENT ON COLUMN t_chat.deleted       IS '软删除标记，true表示已删除';
COMMENT ON COLUMN t_chat.deleted_time  IS '软删除时间';
COMMENT ON COLUMN t_chat.create_time   IS '记录创建时间';
COMMENT ON COLUMN t_chat.update_time   IS '记录最后更新时间，即最后活跃时间';

-- 左侧栏查询主索引：WHERE scene = ? AND user_id = ? AND deleted = false ORDER BY update_time DESC
CREATE INDEX IF NOT EXISTS idx_chat_scene_user_update_time
    ON t_chat (scene, user_id, update_time DESC) WHERE deleted = FALSE;
-- 不带场景过滤时的兜底索引
CREATE INDEX IF NOT EXISTS idx_chat_user_update_time
    ON t_chat (user_id, update_time DESC) WHERE deleted = FALSE;

-- ⚠️ 后端真正用的那条索引（见后端 ChatMapper#listLatestChats / #listChatsBefore 的注释）：
--    后端的会话列表查询【不带 scene / user_id 条件】，
--    上面这两个索引的首列（scene / user_id）没有等值条件就用不上 → 查询退化成「全表 Sort」。
--    这条 (update_time DESC, id DESC) 才能让行值比较 (update_time, id) < (?, ?)
--    当成索引边界（Index Cond）用，游标翻页不用每次全量排序。
CREATE INDEX IF NOT EXISTS idx_chat_update_id
    ON t_chat (update_time DESC, id DESC) WHERE deleted = FALSE;

CREATE OR REPLACE TRIGGER trg_chat_update_time
    BEFORE UPDATE ON t_chat
    FOR EACH ROW EXECUTE FUNCTION fn_set_update_time();


-- -------------------------------------------------------------------------------------
-- 3. 聊天消息表
--    一个对话包含多条消息（一对多）；删对话时消息自动级联清理
-- -------------------------------------------------------------------------------------
CREATE TABLE IF NOT EXISTS t_chat_message (
    id          BIGSERIAL PRIMARY KEY,                    -- 主键，自增
    chat_uuid   VARCHAR(60) NOT NULL,                     -- 关联 t_chat.uuid
    content     TEXT        NOT NULL DEFAULT '',          -- 消息正文
    role        VARCHAR(12) NOT NULL,                     -- 消息角色
    model       VARCHAR(64),                              -- 该条消息实际使用的模型（assistant 有值）
    web_search  BOOLEAN     NOT NULL DEFAULT FALSE,       -- 本轮是否走了联网搜索
    reasoning   TEXT,                                     -- 深度思考模型返回的思维链内容
    status      VARCHAR(16) NOT NULL DEFAULT 'completed', -- 消息状态
    token_count INTEGER     NOT NULL DEFAULT 0,           -- 本条消息消耗的 token 数
    create_time TIMESTAMPTZ NOT NULL DEFAULT CURRENT_TIMESTAMP,
    CONSTRAINT ck_chat_message_role   CHECK (role   IN ('user', 'assistant', 'system')),
    CONSTRAINT ck_chat_message_status CHECK (status IN ('completed', 'interrupted', 'error')),
    CONSTRAINT fk_chat_message_chat FOREIGN KEY (chat_uuid)
        REFERENCES t_chat (uuid) ON DELETE CASCADE ON UPDATE CASCADE
);

COMMENT ON TABLE  t_chat_message IS '聊天消息记录表';
COMMENT ON COLUMN t_chat_message.id          IS '主键ID，自增唯一标识';
COMMENT ON COLUMN t_chat_message.chat_uuid   IS '关联的对话UUID，外键指向 t_chat.uuid';
COMMENT ON COLUMN t_chat_message.content     IS '消息内容';
COMMENT ON COLUMN t_chat_message.role        IS '消息角色：user-用户，assistant-助手，system-系统';
COMMENT ON COLUMN t_chat_message.model       IS '本条消息实际使用的模型编码';
COMMENT ON COLUMN t_chat_message.web_search  IS '本轮是否开启联网搜索';
COMMENT ON COLUMN t_chat_message.reasoning   IS '深度思考模型返回的思维链内容';
COMMENT ON COLUMN t_chat_message.status      IS '消息状态：completed-完整，interrupted-生成中断，error-失败';
COMMENT ON COLUMN t_chat_message.token_count IS '本条消息消耗的token数';
COMMENT ON COLUMN t_chat_message.create_time IS '消息创建时间';

-- 拉取某对话全部消息（有序）：WHERE chat_uuid = ? ORDER BY id ASC
CREATE INDEX IF NOT EXISTS idx_chat_message_chat_id
    ON t_chat_message (chat_uuid, id);
CREATE INDEX IF NOT EXISTS idx_chat_message_create_time
    ON t_chat_message (create_time);

-- ⚠️ 游标分页要用的复合索引（见后端 ChatMessageMapper#listLatest / #listBefore 的注释）：
--    只有 (chat_uuid, id) 的话，行值比较 (create_time, id) < (?, ?) 只能当 Filter 用，
--    每次翻页都要把该会话的消息全捞出来再 Sort。
--
--    ⚠️⚠️ 列顺序【必须带 DESC】：(chat_uuid, create_time DESC, id DESC)，别写成升序！
--       后端的排序是 create_time DESC, id DESC：
--         · 升序索引 → 只能「Backward Scan」才能对上排序，规划器算出来的成本偏高，
--           常常输给下面那个 create_time 单列索引，结果行值比较退化成 Filter + 排序；
--         · 降序索引 → 正向扫就是那个顺序，规划器直接选它，
--           行值比较成了索引边界（Index Cond），一次扫描出结果，不用排序。
--       实测（会话 2000 条消息）：升序索引 = Filter + Incremental Sort（成本 5.88），
--       降序索引 = Index Cond（成本 1.88）。
CREATE INDEX IF NOT EXISTS idx_chat_message_chat_create_id
    ON t_chat_message (chat_uuid, create_time DESC, id DESC);


-- -------------------------------------------------------------------------------------
-- 4. AI 客服知识库表
--    运营可能维护多套知识库，RAG 检索时按 kb_id 过滤
--    只有一个知识库也能用：kb_id 留空(NULL)即可，不影响任何逻辑
-- -------------------------------------------------------------------------------------
CREATE TABLE IF NOT EXISTS t_ai_cs_knowledge_base (
    id              BIGSERIAL PRIMARY KEY,
    code            VARCHAR(64)  NOT NULL,                     -- 知识库编码（'default' 是默认知识库，有含义）
    name            VARCHAR(60)  NOT NULL,                     -- 知识库名称
    description     VARCHAR(255),                             -- 描述
    embedding_model VARCHAR(64)  NOT NULL DEFAULT 'text-embedding-v3',  -- 该库使用的向量模型
    enabled         BOOLEAN      NOT NULL DEFAULT TRUE,        -- 是否启用
    create_time     TIMESTAMPTZ NOT NULL DEFAULT CURRENT_TIMESTAMP,
    update_time     TIMESTAMPTZ NOT NULL DEFAULT CURRENT_TIMESTAMP,
    CONSTRAINT uk_ai_cs_kb_code UNIQUE (code)
);

COMMENT ON TABLE  t_ai_cs_knowledge_base IS 'AI智能客服知识库表';
COMMENT ON COLUMN t_ai_cs_knowledge_base.code            IS '知识库编码';
COMMENT ON COLUMN t_ai_cs_knowledge_base.name            IS '知识库名称';
COMMENT ON COLUMN t_ai_cs_knowledge_base.description     IS '知识库描述';
COMMENT ON COLUMN t_ai_cs_knowledge_base.embedding_model IS '该知识库使用的向量模型编码';
COMMENT ON COLUMN t_ai_cs_knowledge_base.enabled         IS '是否启用';

-- ⚠️ code 上已有唯一约束 uk_ai_cs_kb_code（自带唯一索引），不用再建普通索引
CREATE OR REPLACE TRIGGER trg_ai_cs_kb_update_time
    BEFORE UPDATE ON t_ai_cs_knowledge_base
    FOR EACH ROW EXECUTE FUNCTION fn_set_update_time();


-- -------------------------------------------------------------------------------------
-- 5. 知识库文件表（问答文件 / PDF / Word / TXT 的处理状态）
--
--    status 状态机（对应 enums/AiCustomerServiceMdStatusEnum）：
--      0 待处理 → 1 向量化中 → 2 已完成 ；失败 → 3 失败
--    ⚠️ 表名里的「md」是「只支持 Markdown」时代留下的，现在也收 PDF/Word/TXT
--       （见 support/KnowledgeFileType）。字段含义以本文件注释为准。
-- -------------------------------------------------------------------------------------
CREATE TABLE IF NOT EXISTS t_ai_customer_service_md_storage (
    id                 BIGSERIAL PRIMARY KEY,
    original_file_name VARCHAR(160) NOT NULL,                  -- 原始文件名称
    new_file_name      VARCHAR(160) NOT NULL,                  -- 新命名文件名称（防重名覆盖）
    file_path          VARCHAR(500) NOT NULL,                  -- 文件存储路径（相对存储根目录）
    file_size          BIGINT       NOT NULL,                  -- 文件大小（字节）
    file_hash          VARCHAR(64),                            -- 文件 SHA-256，用于重复上传检测
    status             SMALLINT     NOT NULL DEFAULT 0,        -- 0待处理 1向量化中 2已完成 3失败
    remark             VARCHAR(200),                          -- 备注信息
    kb_id              BIGINT,                                -- 所属知识库（NULL = 默认知识库）
    chunk_count        INTEGER     NOT NULL DEFAULT 0,        -- 切分后的 chunk 总数
    vector_count       INTEGER     NOT NULL DEFAULT 0,        -- 已入库的向量条数
    error_msg          VARCHAR(500),                          -- 处理失败时的错误原因
    embedding_model    VARCHAR(64),                           -- 实际使用的向量模型
    user_id            BIGINT,                                -- 上传人
    deleted            BOOLEAN     NOT NULL DEFAULT FALSE,   -- 软删除标记
    deleted_time       TIMESTAMPTZ,                           -- 软删除时间
    create_time        TIMESTAMPTZ NOT NULL DEFAULT CURRENT_TIMESTAMP,
    update_time        TIMESTAMPTZ NOT NULL DEFAULT CURRENT_TIMESTAMP,
    -- ⚠️ file_md5 放最后：存量库用 ALTER ADD COLUMN 补列时也是追加到末尾，
    --    这样「全新建库」和「存量库增量」两条路径建出来的库结构完全一致（pg_dump diff 为空）
    file_md5           VARCHAR(32),                            -- 文件 MD5：秒传/去重标识（前端能算出来的摘要）
    CONSTRAINT ck_ai_cs_md_status CHECK (status IN (0, 1, 2, 3)),
    CONSTRAINT fk_ai_cs_md_kb FOREIGN KEY (kb_id)
        REFERENCES t_ai_cs_knowledge_base (id) ON DELETE SET NULL ON UPDATE CASCADE
);

COMMENT ON TABLE  t_ai_customer_service_md_storage IS '智能客服知识库文件存储表';
COMMENT ON COLUMN t_ai_customer_service_md_storage.id                 IS '主键ID';
COMMENT ON COLUMN t_ai_customer_service_md_storage.original_file_name IS '原始文件名称';
COMMENT ON COLUMN t_ai_customer_service_md_storage.new_file_name      IS '新命名文件名称（防止名称相同导致覆盖）';
COMMENT ON COLUMN t_ai_customer_service_md_storage.file_path          IS '文件存储路径（相对存储根目录，根目录配在yml）';
COMMENT ON COLUMN t_ai_customer_service_md_storage.file_size          IS '文件大小(字节)';
COMMENT ON COLUMN t_ai_customer_service_md_storage.file_hash          IS '文件SHA-256摘要，用于重复上传检测';
COMMENT ON COLUMN t_ai_customer_service_md_storage.file_md5           IS '文件MD5（32位小写），秒传/去重标识；历史数据为NULL';
COMMENT ON COLUMN t_ai_customer_service_md_storage.status             IS '处理状态：0-待处理 1-向量化中 2-已完成 3-失败';
COMMENT ON COLUMN t_ai_customer_service_md_storage.remark             IS '备注信息';
COMMENT ON COLUMN t_ai_customer_service_md_storage.kb_id              IS '所属知识库ID，NULL表示默认知识库';
COMMENT ON COLUMN t_ai_customer_service_md_storage.chunk_count        IS '文档切分后的chunk总数';
COMMENT ON COLUMN t_ai_customer_service_md_storage.vector_count       IS '已入库的向量条数';
COMMENT ON COLUMN t_ai_customer_service_md_storage.error_msg          IS '处理失败时的错误信息';
COMMENT ON COLUMN t_ai_customer_service_md_storage.embedding_model    IS '实际使用的向量模型编码';
COMMENT ON COLUMN t_ai_customer_service_md_storage.user_id            IS '上传操作人ID';
COMMENT ON COLUMN t_ai_customer_service_md_storage.deleted            IS '软删除标记，true表示已删除';
COMMENT ON COLUMN t_ai_customer_service_md_storage.deleted_time       IS '软删除时间';
COMMENT ON COLUMN t_ai_customer_service_md_storage.create_time        IS '创建时间';
COMMENT ON COLUMN t_ai_customer_service_md_storage.update_time        IS '更新时间';

CREATE INDEX IF NOT EXISTS idx_t_ai_customer_service_md_storage_status
    ON t_ai_customer_service_md_storage (status);
CREATE INDEX IF NOT EXISTS idx_t_ai_customer_service_md_storage_created_time
    ON t_ai_customer_service_md_storage (create_time DESC);
CREATE INDEX IF NOT EXISTS idx_t_ai_customer_service_md_storage_original_file_name
    ON t_ai_customer_service_md_storage (original_file_name);
CREATE INDEX IF NOT EXISTS idx_t_ai_customer_service_md_storage_kb
    ON t_ai_customer_service_md_storage (kb_id) WHERE deleted = FALSE;
CREATE INDEX IF NOT EXISTS idx_t_ai_customer_service_md_storage_hash
    ON t_ai_customer_service_md_storage (file_hash);
-- 秒传查询：(file_md5, kb_id) → 命中即「这份内容已经有了」
-- ⚠️ kb_id 允许为 NULL（默认知识库），部分索引里带 deleted=FALSE 条件
CREATE INDEX IF NOT EXISTS idx_md_storage_md5_kb
    ON t_ai_customer_service_md_storage (file_md5, kb_id) WHERE deleted = FALSE;

CREATE OR REPLACE TRIGGER trg_ai_cs_md_update_time
    BEFORE UPDATE ON t_ai_customer_service_md_storage
    FOR EACH ROW EXECUTE FUNCTION fn_set_update_time();


-- -------------------------------------------------------------------------------------
-- 6. 向量表（RAG 核心）
--
--  ⚠️⚠️ 这张表【必须】是下面这个结构，一个字都不能多、不能少 ⚠️⚠️
--     它不是普通的业务表：结构由 Spring AI 的 PgVectorStore 决定
--     （application.yml → spring.ai.vectorstore.pgvector）。
--     框架启动时执行 CREATE TABLE IF NOT EXISTS —— 表已存在就整段跳过，
--     **随后它按 (id, content, metadata, embedding) 四列往里写**。
--     所以：
--       · 多出任何一列 NOT NULL 且没有默认值（比如 md_storage_id），
--         框架的 INSERT 会直接失败：null value in column "md_storage_id" violates not-null constraint；
--       · metadata 必须是 json 或 jsonb 之一（框架的 INSERT 写的是 ?::jsonb，PG 会做赋值转换）；
--       · 业务信息（文件 ID、块序号、文件名、所属知识库）全部放在 metadata 这个 JSON 里，
--         键名见 support/KnowledgeMetadata：mdStorageId / originalFileName / chunkIndex /
--         heading / kbId / embeddingModel / tokenCount。
--         ⚠️ mdStorageId 存的是【数字】，按它过滤时也得用数字比。
--
--  写在这里是为了两件事：
--    ① 生产库里应用账号没有建表权限时，可由 DBA 预先建好（框架的 initialize-schema 改 false）；
--    ② 新库初始化时结构就位，不必等应用启动。
--
--  ⚠️ 别在这张表上自作主张加列：上面四列的名字和类型是固定的 ——
--     多一列 NOT NULL 且没默认值，框架第一次写向量就会失败。
--     业务信息要加，就放进 metadata 这个 JSON 里。
--
--  ⚠️ 删文件时向量【不会】自动级联删除（框架建的表挂不上我们的外键），
--     由应用侧按 metadata->>'mdStorageId' 自己清理（见 CustomerServiceImpl#deleteFile）。
-- -------------------------------------------------------------------------------------
CREATE TABLE IF NOT EXISTS t_vector_store (
    id          uuid DEFAULT uuid_generate_v4() PRIMARY KEY,  -- 主键，UUID
    content     text,                                        -- 切片后的原始文本
    metadata    json,                                        -- 附加信息 JSON（见上面的键名约定）
    embedding   vector(1024)                                  -- 向量数据(维度必须对上 embedding 模型)
);
-- ⚠️ 四列的可空性刻意与框架保持一致（框架的 DDL 没写 NOT NULL）——
--    两条建表路径建出来的结构必须一字不差，pg_dump -s 的 diff 才是空的。

COMMENT ON TABLE  t_vector_store IS 'RAG向量存储表（结构由 Spring AI PgVectorStore 决定）';
COMMENT ON COLUMN t_vector_store.id        IS '主键，UUID类型';
COMMENT ON COLUMN t_vector_store.content   IS '切片后的文本内容';
COMMENT ON COLUMN t_vector_store.metadata  IS '附加信息JSON：mdStorageId/originalFileName/chunkIndex/heading/kbId/embeddingModel/tokenCount';
COMMENT ON COLUMN t_vector_store.embedding IS '向量数据，维度必须与embedding模型输出一致';

-- HNSW 索引：为高维向量相似性搜索加速，按余弦距离
-- ⚠️ 索引名必须是 t_vector_store_index —— 这是框架按「表名 + _index」推导出来的固定名字。
--    名字不一致的话，框架启动时还会再建一个同名语义的索引（重复索引，白占空间）。
-- ⚠️ 生产环境数据量大时建议 CREATE INDEX CONCURRENTLY（不能在事务里执行），
--    并调大建索引内存：SET maintenance_work_mem = '1GB';
CREATE INDEX IF NOT EXISTS t_vector_store_index
    ON t_vector_store USING hnsw (embedding vector_cosine_ops);


-- -------------------------------------------------------------------------------------
-- 7. 文件上传会话表（分片上传 / 断点续传 / 秒传）
--
--    一行 = 一次上传会话。前端拿着 upload_id 回来就能接着传（断点续传）。
--    合并成功后回写 md_storage_id，指向业务文件表里的那一行。
--
--    status 状态机（对应 enums/AiCustomerServiceFileStatusEnum）：
--      0 上传中 ──分片全部到齐并合并成功──▶ 3 已完成
--        │                                  │
--        └──────────── 合并失败 ────────────┴──▶ 4 失败
--      ⚠️ 1 待处理 / 2 向量化中 是枚举里预留的码位，【当前代码不写】——
--         合并成功后直接置 3（会话到此结束，不占唯一索引），
--         向量化进度记在 t_ai_customer_service_md_storage.status 上（那才是业务文件的进度）。
--
--    ⚠️ file_md5 不加普通唯一索引：同一个文件可以被不同用户/知识库重复上传，
--       「唯一」语义只在下方的【部分唯一索引】里成立 —— 只保证「同一个文件
--       在同一个知识库里，同时只有一个在途上传会话」（防重复上传/并发抢跑）。
--
--    💡 存量库想补这两张表 → 跑 05_chunk_upload.sql（内容与本节等价）。
-- -------------------------------------------------------------------------------------
CREATE TABLE IF NOT EXISTS t_ai_customer_service_file_storage (
    id              BIGSERIAL PRIMARY KEY,
    upload_id       VARCHAR(64)  NOT NULL,                    -- 上传会话ID（前端凭它断点续传/取消）
    file_name       VARCHAR(160) NOT NULL,                    -- 原始文件名（只用于展示，不参与落盘）
    file_md5        VARCHAR(32)  NOT NULL,                    -- 文件MD5：秒传/去重/合并后校验，三处都用它
    file_ext        VARCHAR(16),                             -- 扩展名（不含点），生成存储名用
    file_path       VARCHAR(500),                            -- 合并后文件的存储路径（合并前为空）
    file_size       BIGINT       NOT NULL,                    -- 文件总大小（字节）
    chunk_size      BIGINT       NOT NULL,                    -- 分片大小（字节），续传时前端按它切
    total_chunks    INTEGER      NOT NULL,                    -- 总分片数
    uploaded_chunks INTEGER      NOT NULL DEFAULT 0,          -- 已上传分片数（冗余计数，展示用）
    status          SMALLINT     NOT NULL DEFAULT 0,          -- 0上传中 1待处理(预留) 2向量化中(预留) 3已完成 4失败
    kb_id           BIGINT,                                   -- 所属知识库（NULL = 默认知识库）
    user_id         BIGINT,                                   -- 上传人
    md_storage_id   BIGINT,                                   -- 合并成功后回写的业务文件ID
    remark          VARCHAR(200),                            -- 备注
    error_msg       VARCHAR(500),                            -- 失败原因
    expire_time     TIMESTAMPTZ  NOT NULL DEFAULT (CURRENT_TIMESTAMP + INTERVAL '24 hours'),  -- 会话过期时间
    deleted         BOOLEAN      NOT NULL DEFAULT FALSE,      -- 软删除标记
    create_time     TIMESTAMPTZ NOT NULL DEFAULT CURRENT_TIMESTAMP,
    update_time     TIMESTAMPTZ NOT NULL DEFAULT CURRENT_TIMESTAMP,
    CONSTRAINT ck_file_storage_status      CHECK (status IN (0, 1, 2, 3, 4)),
    CONSTRAINT ck_file_storage_size        CHECK (file_size > 0 AND chunk_size > 0),
    CONSTRAINT ck_file_storage_chunks      CHECK (total_chunks > 0 AND uploaded_chunks >= 0 AND uploaded_chunks <= total_chunks),
    CONSTRAINT uk_file_storage_upload_id   UNIQUE (upload_id),
    CONSTRAINT fk_file_storage_kb          FOREIGN KEY (kb_id)
        REFERENCES t_ai_cs_knowledge_base (id) ON DELETE SET NULL ON UPDATE CASCADE,
    CONSTRAINT fk_file_storage_md          FOREIGN KEY (md_storage_id)
        REFERENCES t_ai_customer_service_md_storage (id) ON DELETE SET NULL ON UPDATE CASCADE
);

COMMENT ON TABLE  t_ai_customer_service_file_storage IS '文件上传会话表（分片上传/断点续传/秒传）';
COMMENT ON COLUMN t_ai_customer_service_file_storage.id              IS '主键ID';
COMMENT ON COLUMN t_ai_customer_service_file_storage.upload_id       IS '上传会话ID，前端凭它断点续传/取消，全局唯一';
COMMENT ON COLUMN t_ai_customer_service_file_storage.file_name       IS '原始文件名，只做展示与记录，不参与落盘（落盘用md5命名）';
COMMENT ON COLUMN t_ai_customer_service_file_storage.file_md5        IS '文件MD5（32位小写），秒传去重标识 + 合并后完整性校验';
COMMENT ON COLUMN t_ai_customer_service_file_storage.file_ext        IS '文件扩展名（不含点）';
COMMENT ON COLUMN t_ai_customer_service_file_storage.file_path       IS '合并后文件的存储路径（合并前为空）';
COMMENT ON COLUMN t_ai_customer_service_file_storage.file_size       IS '文件总大小（字节）';
COMMENT ON COLUMN t_ai_customer_service_file_storage.chunk_size      IS '分片大小（字节），断点续传时前端按它切分';
COMMENT ON COLUMN t_ai_customer_service_file_storage.total_chunks    IS '总分片数';
COMMENT ON COLUMN t_ai_customer_service_file_storage.uploaded_chunks IS '已上传分片数（冗余计数，以分片表为准）';
COMMENT ON COLUMN t_ai_customer_service_file_storage.status          IS '状态：0-上传中 1-待处理(预留) 2-向量化中(预留) 3-已完成 4-失败';
COMMENT ON COLUMN t_ai_customer_service_file_storage.kb_id           IS '所属知识库ID，NULL表示默认知识库';
COMMENT ON COLUMN t_ai_customer_service_file_storage.user_id         IS '上传操作人ID';
COMMENT ON COLUMN t_ai_customer_service_file_storage.md_storage_id   IS '合并成功后回写的业务文件ID，指向 t_ai_customer_service_md_storage.id';
COMMENT ON COLUMN t_ai_customer_service_file_storage.remark          IS '备注信息';
COMMENT ON COLUMN t_ai_customer_service_file_storage.error_msg       IS '失败原因（合并失败/MD5不一致等）';
COMMENT ON COLUMN t_ai_customer_service_file_storage.expire_time     IS '会话过期时间，超过后由清理任务回收（每次传片都会续期）';
COMMENT ON COLUMN t_ai_customer_service_file_storage.deleted         IS '软删除标记，true表示已删除';
COMMENT ON COLUMN t_ai_customer_service_file_storage.create_time     IS '创建时间';
COMMENT ON COLUMN t_ai_customer_service_file_storage.update_time     IS '更新时间（触发器自动维护）';

-- 秒传 / 续传探测：按 MD5 找会话
CREATE INDEX IF NOT EXISTS idx_file_storage_md5
    ON t_ai_customer_service_file_storage (file_md5);
-- 状态筛选：后台扫「上传中/合并中」的会话、失败重试列表
CREATE INDEX IF NOT EXISTS idx_file_storage_status
    ON t_ai_customer_service_file_storage (status);
-- 列表按时间倒序
CREATE INDEX IF NOT EXISTS idx_file_storage_create_time
    ON t_ai_customer_service_file_storage (create_time DESC);
-- 文件名搜索
CREATE INDEX IF NOT EXISTS idx_file_storage_file_name
    ON t_ai_customer_service_file_storage (file_name);
-- 「我的上传列表」
CREATE INDEX IF NOT EXISTS idx_file_storage_user_create
    ON t_ai_customer_service_file_storage (user_id, create_time DESC) WHERE deleted = FALSE;
-- 清理任务扫过期会话
CREATE INDEX IF NOT EXISTS idx_file_storage_expire
    ON t_ai_customer_service_file_storage (expire_time) WHERE status IN (0, 1) AND deleted = FALSE;

-- ⚠️ 防重复上传的唯一闸门：
--    同一个 MD5 + 同一个知识库，只允许存在一个「在途」会话（status 0/1）。
--    · 前端拿同一个文件反复点「上传」→ 第二次命中这条唯一约束 → 转成【续传】而不是新建会话
--    · 两个浏览器同时传同一个文件 → 第二个直接被数据库挡下
--
--    ⚠️ COALESCE(kb_id, 0) 是必须的：kb_id 允许为 NULL（默认知识库），
--       而 PG 的唯一索引里 NULL 互不相等，不套 COALESCE 的话默认知识库这边闸门就失效了。
CREATE UNIQUE INDEX IF NOT EXISTS uk_file_storage_active_md5
    ON t_ai_customer_service_file_storage (file_md5, COALESCE(kb_id, 0))
    WHERE status IN (0, 1) AND deleted = FALSE;

CREATE OR REPLACE TRIGGER trg_file_storage_update_time
    BEFORE UPDATE ON t_ai_customer_service_file_storage
    FOR EACH ROW EXECUTE FUNCTION fn_set_update_time();


-- -------------------------------------------------------------------------------------
-- 8. 文件分片表
--
--    一行 = 一个已落盘的分片。合并时按 chunk_number 升序拼接。
--
--    ⚠️ 两个关键设计：
--      1) 用 file_id 外键关联会话（而不是靠 file_md5 软关联）
--         → 删会话时 CASCADE 把分片记录一并清掉，不会留垃圾行
--      2) 加了 (file_id, chunk_number) 唯一约束
--         → 同一分片重复上传走 UPSERT，天然幂等，不会把 uploaded_chunks 数错
--
--    ⚠️ chunk_number 从 0 开始（和前端切片下标一致，差一位就会重传第 0 片、漏掉最后一片）。
-- -------------------------------------------------------------------------------------
CREATE TABLE IF NOT EXISTS t_file_chunk_info (
    id           BIGSERIAL PRIMARY KEY,
    file_id      BIGINT       NOT NULL,                    -- 关联上传会话表ID
    upload_id    VARCHAR(64)  NOT NULL,                    -- 冗余：会话ID，便于按会话直接查
    file_md5     VARCHAR(32)  NOT NULL,                    -- 冗余：文件MD5，便于按文件聚合查询
    chunk_number INTEGER      NOT NULL,                    -- 分片序号，从0开始
    chunk_path   VARCHAR(500) NOT NULL,                    -- 分片落盘路径
    chunk_size   BIGINT       NOT NULL,                    -- 分片大小（字节）
    chunk_md5    VARCHAR(32),                             -- 分片MD5（可选，前端传了就校验）
    create_time  TIMESTAMPTZ  NOT NULL DEFAULT CURRENT_TIMESTAMP,
    CONSTRAINT ck_file_chunk_number CHECK (chunk_number >= 0),
    CONSTRAINT uk_file_chunk_upload_number UNIQUE (file_id, chunk_number),
    CONSTRAINT fk_file_chunk_file FOREIGN KEY (file_id)
        REFERENCES t_ai_customer_service_file_storage (id) ON DELETE CASCADE ON UPDATE CASCADE
);

COMMENT ON TABLE  t_file_chunk_info IS '文件分片明细表';
COMMENT ON COLUMN t_file_chunk_info.id           IS '主键ID';
COMMENT ON COLUMN t_file_chunk_info.file_id      IS '关联的上传会话ID，外键指向 t_ai_customer_service_file_storage.id';
COMMENT ON COLUMN t_file_chunk_info.upload_id    IS '上传会话ID（冗余字段，方便按会话查询）';
COMMENT ON COLUMN t_file_chunk_info.file_md5     IS '文件MD5（冗余字段，方便按文件聚合查询）';
COMMENT ON COLUMN t_file_chunk_info.chunk_number IS '分片序号，从0开始';
COMMENT ON COLUMN t_file_chunk_info.chunk_path   IS '分片文件存储路径';
COMMENT ON COLUMN t_file_chunk_info.chunk_size   IS '分片大小（字节）';
COMMENT ON COLUMN t_file_chunk_info.chunk_md5    IS '分片MD5，前端传了就做完整性校验';
COMMENT ON COLUMN t_file_chunk_info.create_time  IS '创建时间';

-- 查「某文件已上传哪些分片」（断点续传的核心查询）
CREATE INDEX IF NOT EXISTS idx_file_chunk_file_id
    ON t_file_chunk_info (file_id, chunk_number);
-- 按 MD5 查分片（同一份内容的历史会话也能靠它查出来）
CREATE INDEX IF NOT EXISTS idx_file_chunk_md5
    ON t_file_chunk_info (file_md5);
-- 按会话ID查分片
CREATE INDEX IF NOT EXISTS idx_file_chunk_upload_id
    ON t_file_chunk_info (upload_id);
