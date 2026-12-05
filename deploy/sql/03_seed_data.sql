-- =====================================================================================
--  03 · 初始数据
--  目标库：PostgreSQL 17 + pgvector，库名 robot
--
--  执行前置：02_schema.sql 已执行
--  执行方式：psql -d robot -f 03_seed_data.sql
--  说明：全部 ON CONFLICT DO NOTHING，可重复执行，不会产生重复数据
-- =====================================================================================


-- -------------------------------------------------------------------------------------
-- 1. AI 大模型目录
--    前端「动态选择模型」下拉框的数据源，也是 t_chat.model 的取值来源
--
--    ⚠️ web_search 这一列必须和后端 application.yml 里
--       app.models.<provider>.web-search.enabled 对得上：
--       前端靠它显示「支持联网搜索」的角标，而后端实际能不能联网搜索
--       看的是 yml 里那个开关（不是这一列）。
--       两边对不上 → 用户勾了联网搜索，后端直接返回 400「模型不支持联网搜索」。
--       当前：minimax 开了 web-search，deepseek 没开。
--
--    ⚠️ provider 必须在 app.models 里配过，否则前端列表里根本不会显示它
--       （后端会过滤掉没配 API key 的 provider）。
-- -------------------------------------------------------------------------------------
INSERT INTO t_ai_model (code, name, provider, description, web_search, sort_no) VALUES
    ('MiniMax-M3',       'MiniMax-M3',      'minimax', '项目默认模型，日常对话 / 联网搜索首选',   TRUE,  1),
    ('deepseek-chat',     'DeepSeek-V3',     'deepseek', '通用对话模型，响应快，日常问答首选',     FALSE, 2),
    ('deepseek-reasoner', 'DeepSeek-R1',     'deepseek', '深度思考模型，返回思维链，适合复杂推理', FALSE, 3)
ON CONFLICT (code) DO NOTHING;

-- 其它供应商示例（按需放开，注意 code 不能重复）
-- ⚠️ 放开之前先确认 application.yml 里配了对应的 provider 和 web-search 开关
-- INSERT INTO t_ai_model (code, name, provider, description, web_search, sort_no) VALUES
--     ('qwen3.5-omni-flash', '通义千问 Omni', 'bailian', '阿里云百炼多模态模型',     TRUE,  4),
--     ('qwen3.5:9b',         'Ollama Qwen',   'ollama',  '本地部署的开源模型',       FALSE, 5)
-- ON CONFLICT (code) DO NOTHING;

-- -------------------------------------------------------------------------------------
-- 1b. 修正已有行
--     ⚠️ 上面那条 INSERT 是 ON CONFLICT DO NOTHING —— 重复执行【不会】改已存在的行。
--        改了种子内容（改名 / 改 web_search / 改排序号）之后重跑这个文件，
--        库里已有的行还是老值，得靠下面这几条 UPDATE 跟上来。
--        这几条是幂等的，可以反复跑。
-- -------------------------------------------------------------------------------------
UPDATE t_ai_model SET web_search = TRUE,  sort_no = 1 WHERE code = 'MiniMax-M3';
UPDATE t_ai_model SET web_search = FALSE, sort_no = 2 WHERE code = 'deepseek-chat';
UPDATE t_ai_model SET web_search = FALSE, sort_no = 3 WHERE code = 'deepseek-reasoner';


-- -------------------------------------------------------------------------------------
-- 2. 默认知识库
--    运营上传的问答文件默认挂在这个知识库下
--
--    ⚠️ code = 'default' 那一行是【默认知识库】，有含义：
--       请求里没带知识库 ID 时，上传的文件落到它名下（见 KnowledgeBaseService#resolveKbId）。
--       前端下拉框的选项也来自这张表 —— 别在前端硬编码 1 / 2。
--
--    ⚠️ embedding_model 必须与实际用的向量模型一致：
--       本项目用阿里云百炼 text-embedding-v3（1024 维）。
--       换成 MiniMax embo-01 就得改成 'embo-01'，同时把数据库 t_vector_store.embedding
--       的列维度改成 vector(1536)、application.yml 的两处 dimensions 也跟着改。
-- -------------------------------------------------------------------------------------
INSERT INTO t_ai_cs_knowledge_base (code, name, description, embedding_model)
VALUES ('default', '默认知识库', 'AI 客服默认使用的知识库', 'text-embedding-v3')
ON CONFLICT (code) DO NOTHING;

-- 改了种子内容重跑时,把已有行跟上来（上面的 INSERT 是 ON CONFLICT DO NOTHING,不会改已存在的行）
UPDATE t_ai_cs_knowledge_base SET embedding_model = 'text-embedding-v3' WHERE code = 'default';

-- 多知识库示例
-- INSERT INTO t_ai_cs_knowledge_base (code, name, description, embedding_model) VALUES
--     ('course',   '课程咨询库', '专栏购买与课程内容相关问答', 'text-embedding-v3'),
--     ('vip',      'VIP 讨论群库','社群相关问答',             'text-embedding-v3')
-- ON CONFLICT (code) DO NOTHING;


-- -------------------------------------------------------------------------------------
-- 3. 校验
-- -------------------------------------------------------------------------------------
-- SELECT id, code, name, provider, web_search, sort_no, enabled
-- FROM t_ai_model ORDER BY sort_no, id;
--
-- SELECT id, code, name, embedding_model, enabled
-- FROM t_ai_cs_knowledge_base ORDER BY id;
