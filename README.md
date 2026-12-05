# 小哈 AI 机器人

一个把**大模型能力**和**企业知识库**缝在一起的后端服务。

它做三件事：**接住用户的提问并流式回答**、**把知识库里的内容检索出来喂给模型**、**让运营能把文件传进知识库**。
外加一整套 AI 周边能力：多模态看图、文生图、语音合成、图生视频、工具调用（MCP）、提示词模板。

- 技术栈：Java 21 · Spring Boot 4.1 · Spring AI 2.0 · MyBatis Plus · PostgreSQL 17 + pgvector · Cassandra 5 · Elasticsearch 9
- 前端在独立仓库（Vue3 + Vite + Ant Design），本仓库只管后端

> **关于部署物料**：`deploy/`（中间件编排 + 建表脚本）与 `docs/`（部署指南、分片上传设计说明）
> 按项目约定**不进版本库**，在本地工作区里。本 README 已包含上手所需的全部要点，
> 完整步骤见工作区的 `docs/部署指南.md`。

---

## 一、能做什么

| 能力 | 接口前缀 | 说明 |
|---|---|---|
| 带记忆的对话 | `/v2/ai/**` | 多轮上下文落 Cassandra；支持 `?tools=` 工具调用、点赞点踩、历史回看、回滚 |
| AI 客服（知识库问答） | `/customer-service/**` | 文件上传 → 切分 → 向量化 → 检索 → 带引用作答；多知识库隔离 |
| 提示词渲染 | `/v3/ai/**` | 变量替换后直接返回 |
| 提示词模板 | `/v7/ai/**` | `.st` 模板文件 + 别名映射 |
| 手写版聊天记忆 | `/v4/ai/**` | 内存版滑动窗口，用于对照实验 |
| 结构化输出 | `/v8/ai/**` | 按 schema 约束模型输出 |
| 多模态（看图说话） | `/v9/ai/**` | 图片输入，OpenAI / Anthropic 两种协议分流 |
| 文生图 | `/v10/ai/**` | 产物落盘（厂商链接只有 24 小时有效期） |
| 语音合成 | `/v11/ai/**` | TTS，可选开关，按量计费 |
| 图生视频 | `/v12/ai/**` | 异步任务制，提交 + 轮询 |
| 模型目录 / 会话 | `/v13/**` | 模型清单、会话详情与删除 |
| MCP 工具调用 | `/mcp/ai/**` | 高德地图、GitHub、QQ 等外部工具 |
| 管理接口 | `/admin/**` | 文件版记忆迁移等运维操作 |

> 接口细节以代码为准：`controller/` 包下 24 个控制器，每个类的方法上都有 Swagger 注解，
> 开发期开 `springdoc` 就能在 `/scalar` 看到可交互文档。

---

## 二、架构总览

```mermaid
flowchart TB
    subgraph CLIENT["客户端"]
        WEB["Vue3 前端<br/>独立仓库"]
    end

    subgraph APP["Spring Boot 应用"]
        direction TB
        subgraph API["接口层 · controller"]
            C1["对话族<br/>/v2/ai · /v4/ai · /v7/ai"]
            C2["AI 能力族<br/>/v9/ai · /v10/ai · /v11/ai · /v12/ai"]
            C3["客服族<br/>/customer-service"]
        end

        subgraph CORE["能力层 · service / advisor / tools"]
            S1["对话管线<br/>ChatSupport · Advisor 链"]
            S2["RAG 检索<br/>RagService"]
            S3["文件与向量化<br/>MdVectorizeService"]
            S4["工具注册<br/>ToolRegistry · MCP"]
        end

        subgraph SUPPORT["支撑层 · support / config"]
            X1["模型路由<br/>ChatModelRegistry"]
            X2["切分 / 存储 / 提示词"]
            X3["配置与自检"]
        end
    end

    subgraph AI["外部 AI 服务"]
        M1["MiniMax<br/>Anthropic 协议"]
        M2["阿里百炼<br/>OpenAI 兼容"]
        M3["DeepSeek / Ollama"]
    end

    subgraph STORE["存储"]
        PG[("PostgreSQL<br/>业务数据 + 向量")]
        CAS[("Cassandra<br/>对话上下文")]
        ES[("Elasticsearch<br/>知识块关键词索引")]
    end

    WEB -->|"HTTP · SSE"| API
    API --> CORE
    CORE --> SUPPORT
    CORE --> AI
    CORE --> STORE

    style APP fill:#f7f9fc,stroke:#c9d4e4
    style STORE fill:#fdf6ec,stroke:#e0b877
```

### 分层约定

| 包 | 放什么 | 约定 |
|---|---|---|
| `controller` | HTTP 入口，只做「收参数 → 调 service → 装响应」 | 不写业务逻辑 |
| `service` | 业务编排 | 事务边界在这一层 |
| `advisor` | 挂在 ChatClient 上的横切能力 | 日志、token 统计、SSE 输出、RAG 注入 |
| `support` | 可复用的技术零件 | 切分、存储、摘要、JSON、SSE 协议 |
| `tools` | 工具注册与工具调用预算 | 工具名 ↔ MCP 连接名的映射集中在这里 |
| `domain/dos` + `domain/mapper` | 表结构与 SQL | DO 与表一一对应，Mapper 里写手写 SQL |
| `model/vo` | 请求 / 响应对象 | 校验注解写在这里 |
| `config` | 配置类、装配 | 启动期自检也在这层 |

---

## 三、一次对话是怎么走的

对话类接口共用同一条管线，只是入口不同。**Advisor 链**是这条管线的骨架：

```mermaid
flowchart LR
    REQ["HTTP 请求"] --> CTRL["Controller"]
    CTRL --> ADV1["SimpleLoggerAdvisor<br/>框架自带的调试日志"]
    ADV1 --> ADV2["MyLoggerAdvisor<br/>请求号 · 耗时 · 身份"]
    ADV2 --> ADV3["TokenUsageAdvisor<br/>token 用量统计"]
    ADV3 --> ADV4["StreamAnswerAdvisor<br/>把模型输出转成 SSE 事件"]
    ADV4 --> OPT["CustomerServiceAdvisor<br/>仅客服链路：注入知识库检索结果"]
    OPT --> MODEL["大模型"]
    MODEL --> SSE["SSE 事件流"]

    style OPT fill:#eef4ff,stroke:#5b7fd4
```

> ⚠️ **Advisor 的顺序有讲究**：日志类要在最前（记录到的是最终耗时），输出类要靠后
> （拿到的才是模型真正吐出来的东西）。客服链路额外挂 `CustomerServiceAdvisor`，
> 它在模型调用**之前**把检索到的知识塞进提示词。

### SSE 事件协议

前端只认这 6 种事件（协议只有一处实现：`support/SseChatSupport`）：

| 事件 | 什么时候发 | 前端怎么用 |
|---|---|---|
| `thinking` | 推理模型返回思维链 | 显示「正在思考」折叠区 |
| `message` | 正文增量 | 追加到气泡 |
| `source` | 联网搜索的来源列表 | 渲染引用角标 |
| `knowledge` | 知识库命中了哪些块 | 渲染「依据知识库」区块 |
| `retry` | 厂商挂起了本轮（`pause_turn`），正在重发 | 显示「重试中」提示 |
| `error` | 出错 | 展示错误文案 |

**加事件要前后端一起改** —— 后端 `SseChatSupport` 加一个 `name(...)`，前端 `stream-events.js` 加一个分支。

---

## 四、知识是怎么被找到的

AI 客服回答前要先从知识库里捞出「可能相关的原文块」。这一步是**三路召回 + 融合 + 精排**：

```mermaid
flowchart TB
    Q["用户问题"] --> R1["<b>向量召回</b><br/>PGVector 余弦相似度<br/>管语义相近"]
    Q --> R2["<b>字面召回</b><br/>PG 内内容精确匹配<br/>管型号 / 错误码"]
    Q --> R3["<b>BM25 召回</b><br/>Elasticsearch<br/>管字面相关度"]

    R1 --> F["<b>RRF 融合</b><br/>只看名次，不看分数<br/>k = 60"]
    R2 --> F
    R3 --> F

    F --> RR["<b>Rerank 精排</b>（可选）<br/>qwen3-rerank 交叉编码器<br/>候选 5 条 → 选 3 条"]
    RR --> TH["门槛过滤<br/>绝对距离 + 相对差距<br/>同节去重"]
    TH --> CTX["喂给模型的上下文"]

    style F fill:#eef4ff,stroke:#5b7fd4
    style RR fill:#f3ecfb,stroke:#8d6bbf
```

### 为什么是三路

| 路 | 擅长的查询 | 单独用会漏什么 |
|---|---|---|
| 向量 | 「怎么加入星球」这类语义问题 | 「A3052 支持蓝牙吗」—— 距离超门槛，一条都不给 |
| 字面 | 型号、错误码、API 名这类一个字都不能差的 | 换个说法就召不回 |
| ES | 有语料统计支撑的字面相关度 | 同义改写召不回 |

**任何一路为空都不该提前返回** —— 那正是另一路上场的时机。

### 为什么用 RRF 而不是加权求和

三路的分数**互不可比**：余弦距离是 0~1，BM25 分数跟着语料走，天差地别。
直接相加等于给某一路偷偷加权。RRF 只看**名次**（`1/(k+名次)`），把三路的量纲问题绕开了。

### Rerank 是「锦上添花」

融合只知道名次，看不见正文，判断不了「哪一条最能回答这个问题」。Rerank 把问题和候选放在一起让模型看一遍。
**它挂了不影响主流程** —— 直接退回 RRF 顺序照常作答。

所有旋钮都在 `application.yml` 的 `app.customer-service` 下：距离门槛、每路捞多深、RRF 常数、Rerank 参数。
改完记得配对改开关（`hybrid-enabled` / `rerank.enabled`）—— 它们是「优化前 / 优化后」的对照组开关。

---

## 五、数据存在哪儿

三种存储，各管一摊，**不要混**：

```mermaid
flowchart LR
    subgraph PGDB["PostgreSQL 17 + pgvector"]
        P1["<b>业务表</b><br/>t_chat · t_chat_message<br/>t_ai_model<br/>t_ai_cs_knowledge_base<br/>t_ai_customer_service_md_storage"]
        P2["<b>向量表</b><br/>t_vector_store"]
    end
    subgraph CASDB["Cassandra 5"]
        C1["<b>对话上下文</b><br/>t_ai_chat_memory<br/>每轮写一行快照<br/>靠 TTL 回收"]
    end
    subgraph ESDB["Elasticsearch 9"]
        E1["<b>知识块索引</b><br/>rag_chunk<br/>一个 chunk 一条文档"]
    end

    APP["应用"] --> PGDB
    APP --> CASDB
    APP --> ESDB
    PGDB -.->|"切分 + 向量化后双写"| ESDB

    style PGDB fill:#eef4ff,stroke:#5b7fd4
    style CASDB fill:#eaf7ef,stroke:#4a9c6a
    style ESDB fill:#fff5e8,stroke:#d99436
```

| 存储 | 存什么 | 为什么是它 |
|---|---|---|
| **PostgreSQL** | 会话完整留档、模型目录、知识库文件与状态、向量 | 业务数据需要事务、约束、级联删除；pgvector 让向量检索和业务数据同库同事务 |
| **Cassandra** | 多轮对话的上下文窗口 | 写多读快、按 TTL 自动过期，适合「只要最近几屏」的记忆 |
| **Elasticsearch** | 知识块的字面索引 | BM25 的语料统计是 PG 给不了的 |

> ⚠️ `t_vector_store` 的结构由 **Spring AI 的 PgVectorStore** 决定（只有 `id` / `content` / `metadata` / `embedding` 四列），
> 业务信息（文件 ID、块序号、文件名、知识库）全在 `metadata` 这个 JSON 里。
> **这张表不要自己改结构** —— 框架按固定列写，多一列就插不进去。详见 `deploy/sql/02_schema.sql` 第 6 节。

---

## 六、目录结构

```text
src/main/java/com/quanxiaoha/xiaohaairobot/
├── controller/     24 个控制器：对话族 / AI 能力族 / 客服族 / 管理
├── service/        业务编排：对话管线、RAG、向量化、文件、模型目录
├── advisor/        挂在 ChatClient 上的横切能力（日志 / token / SSE / RAG 注入）
├── support/        技术零件：切分、存储、摘要、SSE 协议、融合算法
├── tools/          工具注册、MCP 分组、调用预算与结果瘦身
├── domain/
│   ├── dos/        表结构映射（7 张表）
│   └── mapper/     MyBatis Plus Mapper + 手写 SQL
├── model/vo/       请求 / 响应对象
├── config/         配置类、装配、启动期自检
├── enums/          状态码等枚举（与数据库 CHECK 约束一一对应）
├── exception/      业务异常
├── aspect/         接口操作日志
├── filter/         请求追踪 ID
└── event/          应用内事件（文件就绪等）

src/main/resources/
├── application.yml         全部配置项与默认值（唯一一份「完整配置」）
├── application-example.yml 本机覆盖模板（复制成 application-local.yml）
├── log4j2.xml              日志排版与滚动策略
└── prompts/*.st            提示词模板
```

---

## 七、跑起来

### 本地开发

```bash
# 1. 起中间件（PostgreSQL + Cassandra + Elasticsearch）
cd deploy && cp .env.example .env && vi .env     # 改密码
docker compose up -d

# 2. 建表
psql -h 127.0.0.1 -U postgres -d robot -f deploy/sql/02_schema.sql
psql -h 127.0.0.1 -U postgres -d robot -f deploy/sql/03_seed_data.sql

# 3. 配置
cp src/main/resources/application-example.yml src/main/resources/application-local.yml
vi src/main/resources/application-local.yml       # 填地址和密钥

# 4. 跑
mvn spring-boot:run
```

`application-local.yml` 会被自动加载，IDEA 里直接点运行也行，不用配 profile。它不进版本库。

### 生产部署

完整的中间件编排、建表顺序、环境变量清单、systemd 配置、验证命令和常见故障，见工作区里的
**`docs/部署指南.md`**。

### 必须配的密钥

| 变量 | 用途 | 缺了会怎样 |
|---|---|---|
| `POSTGRES_URL` / `_USERNAME` / `_PASSWORD` | 数据库 | **起不来** |
| `CASSANDRA_CONTACT_POINTS` | 对话记忆 | **起不来** |
| `DASHSCOPE_EMBEDDING_API_KEY` | 向量模型（百炼） | **起不来**（embedding 是 RAG 的必需品） |
| `MINIMAX_API_KEY` | 聊天模型 | 能起，一发请求就报「provider 没有配置 API key」 |

---

## 八、更多文档

| 位置 | 讲什么 |
|---|---|
| `docs/部署指南.md` | 从零部署：中间件 → 建表 → 配置 → 启动 → 验证 → 排障 |
| `docs/分片上传-断点续传-秒传-设计.md` | 文件上传链路的原理与设计约束 |
| `deploy/README.md` | 部署物料目录说明与两条建库路径 |
| `src/main/resources/application.yml` | 所有配置项、默认值和「为什么这么配」的注释 |
| `src/main/resources/application-example.yml` | 本机覆盖配置模板（复制成 `application-local.yml`） |

> 前三项在工作区里，不在版本库（见本文开头说明）。
