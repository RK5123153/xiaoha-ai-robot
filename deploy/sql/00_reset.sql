-- =====================================================================================
--  00 · 重置：清空所有业务对象
--  目标库：PostgreSQL 17 + pgvector，库名 robot
--
--  用途：测试阶段「删库重建」，先跑这个再跑 01 → 02 → 03 → 04
--  特点：幂等，可反复执行；只删【本项目自己的】对象，不碰数据库里的其他东西
--
--  ⚠️ 含 DROP 语句，执行前确认连的是 robot 测试库
-- =====================================================================================


-- -------------------------------------------------------------------------------------
--  按外键依赖顺序删除（先子表后父表；CASCADE 兜底）
-- -------------------------------------------------------------------------------------
DROP TABLE IF EXISTS t_file_chunk_info                 CASCADE;  -- 文件分片表
DROP TABLE IF EXISTS t_ai_customer_service_file_storage CASCADE;  -- 文件上传会话表
DROP TABLE IF EXISTS t_chat_message                    CASCADE;  -- 聊天消息表
DROP TABLE IF EXISTS t_vector_store                    CASCADE;  -- 向量表
DROP TABLE IF EXISTS t_ai_customer_service_md_storage  CASCADE;  -- 知识库文件表
DROP TABLE IF EXISTS t_ai_cs_knowledge_base            CASCADE;  -- 知识库表
DROP TABLE IF EXISTS t_chat                            CASCADE;  -- 聊天对话表
DROP TABLE IF EXISTS t_ai_model                        CASCADE;  -- AI 模型目录表

-- 表删掉后，挂在表上的触发器会一起消失，但触发器函数是独立对象，需要单独删
DROP FUNCTION IF EXISTS fn_set_update_time()           CASCADE;

-- 索引随表自动删除，无需单独 DROP

-- ⚠️ 本脚本【不删】t_kg_document —— 那是早期设计遗留的表，应用代码里没有任何地方引用它。
--    开发库上它还留着几百行历史数据，要清就自己单独 DROP，别混进部署脚本里。


-- -------------------------------------------------------------------------------------
--  核对：下面这条查询应该查不到任何业务表
-- -------------------------------------------------------------------------------------
-- SELECT table_name FROM information_schema.tables
-- WHERE table_schema = 'public'
--   AND table_name IN ('t_chat','t_chat_message','t_ai_model',
--                      't_ai_cs_knowledge_base',
--                      't_ai_customer_service_md_storage','t_vector_store',
--                      't_ai_customer_service_file_storage','t_file_chunk_info');


-- =====================================================================================
--  【可选】核弹级重置 —— 删掉 public schema 下的一切（含扩展、含其他人的表）
--  仅在确认这个库里【只有】本项目的表时才用，执行后需要重跑 01 重新启用扩展
--
--  DROP SCHEMA public CASCADE;
--  CREATE SCHEMA public;
--  CREATE EXTENSION IF NOT EXISTS vector;
--  CREATE EXTENSION IF NOT EXISTS hstore;
--  CREATE EXTENSION IF NOT EXISTS "uuid-ossp";
-- =====================================================================================
