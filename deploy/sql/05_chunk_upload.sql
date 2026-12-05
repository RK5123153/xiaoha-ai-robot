-- =====================================================================================
--  05 · 分片上传 / 断点续传 / 秒传（【增量脚本】）
--  目标库：PostgreSQL 17 + pgvector，库名 robot
--
--  执行前置：02_schema.sql 已执行
--  执行方式：psql -d robot -f 05_chunk_upload.sql
--  幂等性：全部 CREATE ... IF NOT EXISTS / ADD COLUMN IF NOT EXISTS，可反复执行
--
--  ┌───────────────────────── 新增对象清单 ─────────────────────────┐
--  │  t_ai_customer_service_file_storage   上传会话（文件元数据）     │
--  │  t_file_chunk_info                    分片明细                  │
--  │  md_storage.file_md5                  秒传索引列（+ 1 个索引）   │
--  └──────────────────────────────────────────────────────────────┘
--
--  ⚠️ 什么时候用哪个脚本
--     · 【新服务器】→ 不用管这个文件，跑 00 → 01 → 02 → 03 → 04 就齐了
--       （02_schema.sql 里已经包含这两张表了，见其第 7、8 节）
--     · 【存量库】  → 只跑这个文件，补建这两张表 + 补 file_md5 列
--       （不动已有的 6 张表结构，最小改动面，运维最省心）
--
--  ⚠️ 存量库别指望用 02_schema.sql 代替本文件
--     `CREATE TABLE IF NOT EXISTS` 在表【已存在】时会整段跳过 ——
--     存量库重跑 02，md_storage.file_md5 这一列是加不上的（表存在 → 建表语句整段跳过）。
--     02 的幂等只保证「不报错、不改坏已有结构」，不保证「把新加的列补齐」。
--     补列、增量建表，一律走本文件。
--
--  🔁 两份 DDL 必须保持一致
--     本文件第 1、2 节的 DDL 与 02_schema.sql 的第 7、8 节是【等价】的。
--     改了任何一边都要同步另一边，校验方法（两条路径建出来的库结构应完全一致）：
--
--       -- 路径 A：新库
--       psql -d robot_a -f 00_reset.sql -f 01_extensions.sql -f 02_schema.sql
--       -- 路径 B：存量库（模拟：先建 6 张表，再补增量）
--       psql -d robot_b -f 00_reset.sql -f 01_extensions.sql -f 02_schema.sql
--       psql -d robot_b -c "DROP TABLE t_file_chunk_info, t_ai_customer_service_file_storage CASCADE;
--                           ALTER TABLE t_ai_customer_service_md_storage DROP COLUMN file_md5;"
--       psql -d robot_b -f 05_chunk_upload.sql
--       -- 对比：两个库的结构应一字不差
--       diff <(pg_dump -s robot_a) <(pg_dump -s robot_b)
--
--  💡 为什么不把上传会话直接塞进 md_storage
--     t_ai_customer_service_md_storage 是【业务文件表】：
--       · RAG 链路（向量化 / 检索 / 级联删除）全都依赖它
--       · 它上面还挂着 kb_id / chunk_count / vector_count / embedding_model
--         / user_id / 软删除等字段
--     往里塞上传进度 = 状态位打架、清理时容易误删资产。
--     所以改成分层：
--
--         上传会话层（本脚本新增 2 张表）
--              │  分片上传 → 合并 → 校验 MD5
--              ▼
--         业务文件层（t_ai_customer_service_md_storage，原表不动）
--              │  status: 0待处理 → 1向量化中 → 2已完成
--              ▼
--         向量层（t_vector_store，由 Spring AI PgVectorStore 建，见 02_schema.sql 第 6 节）
--
--     秒传索引放在业务表的 file_md5 上（见下面 ALTER），这样
--     「md5 → 业务文件」的映射不依赖上传会话是否还在。
-- =====================================================================================


-- -------------------------------------------------------------------------------------
-- 0. update_time 自动维护函数
--    02_schema.sql 里已经建过，这里再兜一份 —— 让 05 单独执行也不会报错
-- -------------------------------------------------------------------------------------
CREATE OR REPLACE FUNCTION fn_set_update_time() RETURNS TRIGGER AS $$
BEGIN
    NEW.update_time = CURRENT_TIMESTAMP;
    RETURN NEW;
END;
$$ LANGUAGE plpgsql;


-- -------------------------------------------------------------------------------------
-- 1. 文件上传会话表（文件元数据）
--
--    一行 = 一次上传会话。前端拿着 upload_id 回来就能接着传（断点续传）。
--    合并成功后回写 md_storage_id，指向业务文件表里的那一行。
--
--    status 状态机（对应 enums/AiCustomerServiceFileStatusEnum）：
--      0 上传中 ──分片全部到齐并合并成功──▶ 3 已完成
--        │                                  │
--        └──────────── 合并失败 ────────────┴──▶ 4 失败
--      ⚠️ 1 待处理 / 2 向量化中 是枚举里预留的码位，【当前代码不写】——
--         合并成功后直接置 3（会话到此结束），向量化进度记在业务文件表上。
--
--    ⚠️ file_md5 不加普通唯一索引：同一个文件可以被不同用户/知识库重复上传，
--       「唯一」语义只在下方的【部分唯一索引】里成立 —— 只保证「同一个文件
--       在同一个知识库里，同时只有一个在途上传会话」（防重复上传/并发抢跑）。
-- =====================================================================================
CREATE TABLE IF NOT EXISTS t_ai_customer_service_file_storage (
    id              BIGSERIAL PRIMARY KEY,
    upload_id       VARCHAR(64)  NOT NULL,                    -- 上传会话ID（前端凭它续传/取消）
    file_name       VARCHAR(160) NOT NULL,                    -- 原始文件名（只用于展示，不参与落盘）
    file_md5        VARCHAR(32)  NOT NULL,                    -- 文件MD5：秒传/去重/合并后校验，三处都用它
    file_ext        VARCHAR(16),                             -- 扩展名（不含点），生成存储名用
    file_path       VARCHAR(500),                            -- 合并后文件的存储路径（合并前为空）
    file_size       BIGINT       NOT NULL,                    -- 文件总大小（字节）
    chunk_size      BIGINT       NOT NULL,                    -- 分片大小（字节），续传时前端要按它切
    total_chunks    INTEGER      NOT NULL,                    -- 总分片数
    uploaded_chunks INTEGER      NOT NULL DEFAULT 0,          -- 已上传分片数（冗余，展示用）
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
-- 2. 文件分片表
--
--    一行 = 一个已落盘的分片。合并时按 chunk_number 升序拼接。
--
--    ⚠️ 两个关键设计：
--      1) 用 file_id 外键关联会话（而不是靠 file_md5 软关联）
--         → 删会话时 CASCADE 把分片记录一并清掉，不会留垃圾行
--      2) 加了 (file_id, chunk_number) 唯一约束
--         → 同一分片重复上传走 UPSERT，天然幂等，不会把 uploaded_chunks 数错
--
--    ⚠️ chunk_number 从 0 开始（和前端切片下标一致）。
-- =====================================================================================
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


-- -------------------------------------------------------------------------------------
-- 3. 业务文件表补一列 file_md5（秒传索引落在这里）
--
--    为什么不直接用 file_hash？
--      · file_hash 存的是 SHA-256（后端算），前端算不出来 → 前端没法做秒传判定
--      · 秒传必须由「前端能算出来的摘要」做标识 → 用 MD5
--    两个摘要并存，各司其职：
--      file_md5  → 秒传 / 去重 / 合并后一致性校验（前端算，前后端都能算）
--      file_hash → SHA-256，可选，服务端合并时顺手算，验完整性
--
--    ⚠️ 这是纯增量：加列 + 加索引，不动原有列，已有数据不受影响。
--    历史数据（只有 file_hash 是 SHA-256）file_md5 为 NULL，不参与秒传判定，
--    要支持的话回填：UPDATE ... SET file_md5 = md5(文件内容) 无法在库里算，
--    只能让后端补一次扫描任务。
-- =====================================================================================
ALTER TABLE t_ai_customer_service_md_storage
    ADD COLUMN IF NOT EXISTS file_md5 VARCHAR(32);

COMMENT ON COLUMN t_ai_customer_service_md_storage.file_md5 IS '文件MD5（32位小写），秒传/去重标识；历史数据为NULL';

-- 秒传查询：(file_md5, kb_id) → 命中即「这份内容已经有了」
CREATE INDEX IF NOT EXISTS idx_md_storage_md5_kb
    ON t_ai_customer_service_md_storage (file_md5, kb_id) WHERE deleted = FALSE;


-- =====================================================================================
--  核对
-- =====================================================================================
-- SELECT table_name FROM information_schema.tables
-- WHERE table_schema = 'public'
--   AND table_name IN ('t_ai_customer_service_file_storage', 't_file_chunk_info');
--
-- SELECT indexname, indexdef FROM pg_indexes
-- WHERE tablename IN ('t_ai_customer_service_file_storage', 't_file_chunk_info')
-- ORDER BY indexname;
-- =====================================================================================
