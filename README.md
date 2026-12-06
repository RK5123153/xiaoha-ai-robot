# 小哈 AI 机器人

一个把**大模型能力**和**企业知识库**缝在一起的后端服务。

**Java 21 · Spring Boot 4.1 · Spring AI 2.0 · MyBatis Plus · PostgreSQL 17 + pgvector · Cassandra 5 · Elasticsearch 9**

前端在独立仓库（Vue3 + Vite + Ant Design），本仓库只管后端。

---

## 它做什么

| 能力 | 接口前缀 |
|---|---|
| 带记忆的对话、工具调用（SSE 流式） | `/v2/ai/**` |
| AI 客服：知识库问答、文件上传、向量检索 | `/customer-service/**` |
| 多模态看图 / 文生图 / 语音合成 / 图生视频 | `/v9/ai` `/v10/ai` `/v11/ai` `/v12/ai` |
| 提示词渲染与模板、结构化输出 | `/v3/ai` `/v7/ai` `/v8/ai` |
| 模型目录与会话管理 | `/v13/**` |

完整接口清单见 [`docs/架构说明.md`](docs/架构说明.md)。

## 三个核心机制

- **对话管线**：Advisor 链统一处理日志、token 统计、SSE 输出与知识注入，6 种 SSE 事件协议
- **混合检索**：向量 / 字面 / BM25 三路召回 → RRF 融合 → Rerank 精排 → 门槛过滤
- **文件上传**：分片上传 + 断点续传 + 秒传，合并后自动切分、向量化、入库

## 快速开始

```bash
# 中间件（PostgreSQL + Cassandra + Elasticsearch）
cd deploy && cp .env.example .env && vi .env && docker compose up -d

# 建表
psql -h 127.0.0.1 -U postgres -d robot -f deploy/sql/02_schema.sql
psql -h 127.0.0.1 -U postgres -d robot -f deploy/sql/03_seed_data.sql

# 配置（地址、密钥都在这里）
cp src/main/resources/application-example.yml src/main/resources/application-local.yml

# 跑
mvn spring-boot:run
```

## 文档

| 文档 | 内容 |
|---|---|
| [`docs/架构说明.md`](docs/架构说明.md) | 分层结构、请求链路、SSE 协议、检索链路、存储分工、目录结构 |
| [`docs/部署指南.md`](docs/部署指南.md) | 从零部署：中间件 → 建表 → 配置 → 启动 → 验证 → 排障 |
| [`docs/分片上传-断点续传-秒传-设计.md`](docs/分片上传-断点续传-秒传-设计.md) | 文件上传链路的原理与设计约束 |
| [`deploy/README.md`](deploy/README.md) | 部署物料目录说明与两条建库路径 |

> 文档里的图是 Mermaid 语法，用支持 Mermaid 的编辑器打开即可渲染
> （VS Code 装 Markdown Preview Mermaid 插件、Typora、Obsidian 等）。

## 配置

全部配置项与默认值在 `src/main/resources/application.yml`，每项都带「为什么这么配」的注释。
本机覆盖写 `application-local.yml`（不入版本库）；生产用环境变量注入密钥。
