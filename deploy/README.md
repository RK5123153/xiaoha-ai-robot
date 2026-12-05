# 部署包 · 目录说明

小哈 AI 机器人（Spring Boot 4 + MyBatis Plus + PostgreSQL 17 + pgvector + Cassandra + Elasticsearch）的部署物料。

> 完整的部署步骤见 [`../docs/部署指南.md`](../docs/部署指南.md) —— 本文件只是「目录里有什么、各自干什么」。

## 目录结构

```text
deploy/
├── compose.yaml          本项目用到的三个中间件（PG+pgvector / Cassandra / ES+IK）
├── .env.example          敏感配置模板（复制成 .env 后改）
└── sql/
    ├── 00_reset.sql       清空所有业务对象（幂等）
    ├── 01_extensions.sql  启用 pgvector / hstore / uuid-ossp
    ├── 02_schema.sql      全部 8 张表 + 索引 + 触发器（幂等）
    ├── 03_seed_data.sql   初始数据（模型目录 + 默认知识库）
    ├── 04_verify.sql      部署校验（9 项检查 + 端到端自检）
    ├── 05_chunk_upload.sql 分片上传增量脚本（存量库专用）
    └── demo/
        ├── 90_biz_queries.sql            业务 SQL 演示 + Mapper 参考
        └── 91_chunk_upload_queries.sql   分片上传业务 SQL 演示 + Mapper 参考
```

## 执行顺序

| 场景 | 顺序 |
|---|---|
| 新服务器 / 删库重建 | `00` → `01` → `02` → `03` → `04` |
| 存量库补分片上传功能 | `05` → `04` |
| 只看业务 SQL 参考 | `demo/90`、`demo/91`（**会写演示数据**，别在生产库跑） |

## 三条要注意的坑

| # | 坑 | 后果 | 怎么办 |
|---|---|---|---|
| 1 | `t_vector_store` 的结构 | 框架按 4 列写入，多一列 NOT NULL 就插不进去 | 用 `02_schema.sql` 里的版本，别自己改这张表 |
| 2 | `t_vector_store.embedding` 的维度 | 与 embedding 模型对不上 → 插入报 `expected N dimensions, not M` | 百炼 text-embedding-v3 = **1024**；换模型要同时改 SQL、application.yml 两处 dimensions |
| 3 | `CREATE TABLE IF NOT EXISTS` 的幂等边界 | 存量库重跑 `02` **加不上新列** | 补列一律走 `05_chunk_upload.sql` |

## 验证记录（2026-12-05）

本包在 PostgreSQL 17 上实跑过，结果如下：

| 验证项 | 结果 |
|---|---|
| 路径 A：`00 → 01 → 02 → 03 → 04` 全链路 | ✅ 5 个脚本全部执行成功 |
| 路径 B：存量库增量（先建 6 张表 → 删两张分片表 + `file_md5` 列 → 跑 `05`） | ✅ 执行成功 |
| **两条路径结构等价** | ✅ **155 个对象逐项比对，完全一致**（列 / 索引 / 约束 / 可空性 / 默认值） |
| 与线上库 `robot` 结构对比 | ✅ 一致，**只有 1 处差异**：`t_ai_cs_knowledge_base.embedding_model` 的默认值 —— 脚本是 `text-embedding-v3`（与项目配置一致），线上库是 `BAAI/bge-m3`（**线上库漂移了**，需要的话手工改回去：`UPDATE t_ai_cs_knowledge_base SET embedding_model='text-embedding-v3' WHERE code='default';`） |
| 演示脚本 `demo/90`、`demo/91` | ✅ 执行成功 |
| 框架写入语句（`INSERT INTO t_vector_store (id, content, metadata, embedding) VALUES (?,?,?::jsonb,?)` + `ON CONFLICT`） | ✅ 能落到本包建的表上 |
| `metadata->>'mdStorageId'` 过滤 | ✅ 命中 |

> 线上库里还有一张 `t_kg_document` —— 早期设计遗留的表，应用代码里没有任何地方引用它，不属于本包的结构，删不删都行。

## 版本对照

| 组件 | 版本 | 来源 |
|---|---|---|
| PostgreSQL + pgvector | 17（`pgvector/pgvector:pg17`） | 会话留档 / 知识库 / 向量 |
| Cassandra | 5.0.4 | 聊天上下文记忆 |
| Elasticsearch | 9.4.2 + analysis-ik 9.4.2 | RAG 关键词召回 |

## 与主仓的关系

- 这些文件**不在版本库里**（主仓 `.gitignore` 已忽略 `deploy/` 和 `docs/`）—— 它们是运维物料，跟着机器走，不跟着代码走。
- 需要它们进版本库的话，把 `.gitignore` 里那两行去掉即可。
