# 部署包 · 目录说明

小哈 AI 机器人的部署物料：中间件编排 + 建表脚本。

> 完整的操作步骤（怎么起、怎么配、怎么验证、出问题怎么查）见 [`../docs/部署指南.md`](../docs/部署指南.md)。
> 本文件只讲「目录里有什么、各自干什么、什么顺序跑」。

## 部署流程

```mermaid
flowchart TD
    A["起中间件<br/>docker compose up -d"] --> B{"三个服务<br/>都 healthy？"}
    B -->|"否"| B1["看日志排查<br/>docker compose logs"]
    B1 --> A
    B -->|"是"| C["建表<br/>00 → 01 → 02 → 03"]
    C --> D["校验<br/>04_verify.sql"]
    D --> E{"校验通过？"}
    E -->|"否"| C
    E -->|"是"| F["配置应用<br/>环境变量 / application-local.yml"]
    F --> G["启动<br/>java -jar"]
    G --> H["冒烟<br/>curl /v13/models"]
```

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
    ├── 04_verify.sql      部署校验（结构检查 + 端到端自检）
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

## 版本对照

| 组件 | 版本 | 用途 |
|---|---|---|
| PostgreSQL + pgvector | 17（`pgvector/pgvector:pg17`） | 会话留档 / 知识库 / 向量 |
| Cassandra | 5.0.4 | 聊天上下文记忆 |
| Elasticsearch | 9.4.2 + analysis-ik 9.4.2 | RAG 关键词召回 |

## 与主仓的关系

- 这些文件跟着主仓一起进版本库，改了脚本和编排要一起提交。
- 密钥**不**进版本库：`.env`（由 `.env.example` 复制而来）和 `application-local.yml` 都在 `.gitignore` 里。
- 部署时把 `compose.yaml` 和 `sql/` 拷到服务器上，`docs/部署指南.md` 是配套的操作手册。
