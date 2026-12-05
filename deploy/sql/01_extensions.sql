-- =====================================================================================
--  01 · 扩展准备：pgvector 向量扩展
--  目标库：PostgreSQL 17 + pgvector，库名 robot
--
--  ⚠️ 必须先跑这个，确认 vector 扩展可用，再跑 02_schema.sql
--
--  执行方式：psql -d robot -f 01_extensions.sql
-- =====================================================================================


-- -------------------------------------------------------------------------------------
-- ① 查扩展【是否可用】—— 先看这个
--    看 available_version 这一列：
--      · 有这一行 = 服务器已安装 pgvector，可以 CREATE EXTENSION  → 继续往下跑
--      · 没有这一行 = 服务器没装 → 看文末的【安装说明】
-- -------------------------------------------------------------------------------------
SELECT name, default_version, installed_version, comment
FROM pg_available_extensions
WHERE name IN ('vector', 'hstore', 'uuid-ossp')
ORDER BY name;


-- -------------------------------------------------------------------------------------
-- ② 查【已启用】的扩展
-- -------------------------------------------------------------------------------------
SELECT extname, extversion FROM pg_extension ORDER BY extname;


-- -------------------------------------------------------------------------------------
-- ③ 启用扩展（需要超级用户权限，或由 DBA 预先建好）
--    · vector     ：pgvector，向量存储 + 相似度检索（必需）
--    · hstore     ：键值对类型，框架启动时也会 CREATE EXTENSION IF NOT EXISTS
--    · uuid-ossp  ：提供 uuid_generate_v4() —— t_vector_store 的主键默认值用它
--                   （框架的 id-type: UUID 会生成 "uuid DEFAULT uuid_generate_v4()"）
--                   注：PG13+ 内置 gen_random_uuid()，但 uuid_generate_v4() 来自 uuid-ossp，
--                   两者不是一回事，框架用的是后者。
--
--    ⚠️ 生产环境若应用账号没有建扩展的权限：
--       由 DBA 用超级用户跑一次本段，之后把 application.yml 里
--       spring.ai.vectorstore.pgvector.initialize-schema 改成 false
--       （框架启动时不再 CREATE EXTENSION）。
-- -------------------------------------------------------------------------------------
CREATE EXTENSION IF NOT EXISTS vector;
CREATE EXTENSION IF NOT EXISTS hstore;
CREATE EXTENSION IF NOT EXISTS "uuid-ossp";


-- -------------------------------------------------------------------------------------
-- ④ 验证 pgvector 已就绪
--    能返回 0.029286... 说明余弦距离运算符 <=> 可用
-- -------------------------------------------------------------------------------------
SELECT '[1,2,3]'::vector <=> '[1,2,4]'::vector AS cosine_distance;


-- -------------------------------------------------------------------------------------
-- ⑤ 确认 pgvector 版本（>= 0.5.0 才有 HNSW 索引）
-- -------------------------------------------------------------------------------------
-- SELECT extversion FROM pg_extension WHERE extname = 'vector';


-- =====================================================================================
--  【如果 ① 里查不到 vector 这一行】说明服务器没装 pgvector
--
--  方案 A（推荐）：找运维在服务器上安装
--       # Debian / Ubuntu + PostgreSQL 17
--       apt-get install -y postgresql-17-pgvector
--       # 装完重启 PostgreSQL，再重跑本文件
--       # 源码编译：https://github.com/pgvector/pgvector
--
--  方案 B：把向量数据放独立的向量库（Milvus / Qdrant / Elasticsearch）
--       PostgreSQL 只保留 t_ai_customer_service_md_storage，
--       02_schema.sql 里的 t_vector_store 那一段不要执行
-- =====================================================================================
