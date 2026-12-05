-- =====================================================================================
--  91 · 分片上传 / 断点续传 / 秒传 —— 业务 SQL 演示 + Mapper 参考
--  目标库: PostgreSQL 17 + pgvector，库名 robot
--  执行方式: psql -d robot -f 91_chunk_upload_queries.sql
--
--  ✅ 本文件【零参数】整份可直接执行（所有 ? / :name 占位符都换成了常量或子查询）
--
--  ⚠️ 副作用提示：执行后会真的写入演示数据（1 条上传会话 + 3 条分片记录）
--     跑完想清干净 → DELETE ... （文末有清理语句）
--
--  ⚠️ 上传会话的状态码（enums/AiCustomerServiceFileStatusEnum）：
--     0 上传中 / 3 已完成 / 4 失败 —— 没有「合并中」「已过期」这两个状态，
--     照着下面的码值执行，别推错了。
--
--  对应表：t_ai_customer_service_file_storage（上传会话）
--          t_file_chunk_info           （分片明细）
--          t_ai_customer_service_md_storage（合并成功后回写的业务文件）
--
--  第一部分 · 三个核心接口的 SQL（探测 / 上传 / 合并）
--  第二部分 · 清理与统计
--  文末     · MyBatis-Plus 参数化写法模板（全部注释，不会被执行）
-- =====================================================================================


-- -------------------------------------------------------------------------------------
-- ⓪ 清掉上一轮演示数据
--    本文件要能【反复执行】：先删演示会话（分片记录由外键 CASCADE 一起清）
--    和演示业务文件，再重新走一遍完整流程
-- -------------------------------------------------------------------------------------
DELETE FROM t_ai_customer_service_file_storage WHERE upload_id = 'demo-upload-0001';
DELETE FROM t_ai_customer_service_md_storage
WHERE file_md5 = '9e107d9d372bb6826bd81d3542a419d6'
  AND original_file_name = '产品说明手册.zip';


-- =====================================================================================
--  第一部分 · 核心流程
-- =====================================================================================

-- -------------------------------------------------------------------------------------
-- ① 【秒传探测】前端拿着 MD5 来问：这个文件服务端有了吗？
--     命中条件：同一个知识库下，这份内容已经存在且已向量化完成
--     → 命中就秒传，前端连分片都不用传
--
--    ⚠️ kb_id 用 IS NOT DISTINCT FROM 而不是 = ：kb_id 允许为 NULL（默认知识库），
--       用 = 的话 NULL = NULL 结果是 NULL（不成立），默认知识库永远命不中。
-- -------------------------------------------------------------------------------------
SELECT m.id                AS "业务文件ID",
       m.original_file_name AS "文件名",
       m.file_path         AS "文件路径",
       m.file_size         AS "文件大小",
       m.kb_id             AS "知识库",
       m.status            AS "状态(2=已完成)",
       m.vector_count      AS "向量条数"
FROM t_ai_customer_service_md_storage m
WHERE m.file_md5 = '9e107d9d372bb6826bd81d3542a419d6'
  AND m.kb_id IS NOT DISTINCT FROM NULL          -- 默认知识库
  AND m.status = 2
  AND m.deleted = FALSE
ORDER BY m.id DESC
LIMIT 1;


-- -------------------------------------------------------------------------------------
-- ①b 【在途业务记录】同一份内容正在处理中（待处理 / 向量化中）
--      这一档【不能秒传】（还没处理完，引用过去是空的），
--      但也【不该让用户重新传一遍】（会白传，还会产生重复向量）
--      → 前端提示「该文件正在处理中，请稍后刷新」
-- -------------------------------------------------------------------------------------
SELECT m.id                 AS "业务文件ID",
       m.original_file_name AS "文件名",
       m.status             AS "状态(0待处理/1向量化中/3失败)",
       m.update_time        AS "更新时间"
FROM t_ai_customer_service_md_storage m
WHERE m.file_md5 = '9e107d9d372bb6826bd81d3542a419d6'
  AND m.kb_id IS NOT DISTINCT FROM NULL
  AND m.status IN (0, 1, 3)
  AND m.deleted = FALSE
ORDER BY m.id DESC
LIMIT 1;


-- -------------------------------------------------------------------------------------
-- ② 【续传探测】没命中秒传，就找「上一次没传完」的在途会话
--     命中 → 把 upload_id / chunk_size / total_chunks / 已传分片号返回给前端
--     前端只补传缺失的那几片
--
--    ⚠️ 这一步同时是「防重复上传」的落点：
--       数据库侧还有 uk_file_storage_active_md5 这条部分唯一索引兜底，
--       两个浏览器同时传同一个文件时，第二个插入会直接被约束挡下（23505）。
-- -------------------------------------------------------------------------------------
SELECT f.id              AS "会话ID",
       f.upload_id       AS "upload_id",
       f.file_name       AS "文件名",
       f.file_size       AS "总大小",
       f.chunk_size      AS "分片大小",
       f.total_chunks    AS "总分片",
       f.uploaded_chunks AS "已传分片",
       f.status          AS "状态(0上传中)",
       f.expire_time     AS "过期时间"
FROM t_ai_customer_service_file_storage f
WHERE f.file_md5 = '9e107d9d372bb6826bd81d3542a419d6'
  AND f.kb_id IS NOT DISTINCT FROM NULL
  AND f.status IN (0, 1)
  AND f.deleted = FALSE
ORDER BY f.id DESC
LIMIT 1;


-- -------------------------------------------------------------------------------------
-- ③ 【断点续传的关键查询】这个会话已经落盘了哪些分片
--     返回的分片号列表 = 前端【不用再传】的片
-- -------------------------------------------------------------------------------------
SELECT c.chunk_number AS "分片号",
       c.chunk_size   AS "分片大小",
       c.chunk_path   AS "落盘路径",
       c.create_time  AS "上传时间"
FROM t_file_chunk_info c
WHERE c.file_id = (SELECT id
                   FROM t_ai_customer_service_file_storage
                   WHERE upload_id = 'demo-upload-0001')
ORDER BY c.chunk_number;


-- -------------------------------------------------------------------------------------
-- ④ 【新建上传会话】前端既没命中秒传、也没有在途会话时走这里
--     upload_id 由服务端生成，不信任前端传值
--     （演示脚本这里用固定值 'demo-upload-0001'，方便后面几条语句引用同一个会话；
--      生产环境是 UUID.randomUUID()，见文末 Java 写法）
--     total_chunks = ceil(file_size / chunk_size)
--
--    ⚠️ 这一步要能扛住并发：两个请求同时进来时，
--       uk_file_storage_active_md5 会让其中一个报唯一约束冲突，
--       服务端捕获后转成「续传」分支（见文末的 Java 写法）。
-- -------------------------------------------------------------------------------------
INSERT INTO t_ai_customer_service_file_storage
    (upload_id, file_name, file_md5, file_ext, file_size,
     chunk_size, total_chunks, status, kb_id, user_id)
VALUES ('demo-upload-0001',
        '产品说明手册.zip',
        '9e107d9d372bb6826bd81d3542a419d6',
        'zip',
        31457280,                     -- 30 MB
        10485760,                     -- 10 MB / 片
        3,                            -- ceil(31457280 / 10485760)
        0,                            -- 0 = 上传中
        NULL,                         -- 默认知识库
        1)
RETURNING id, upload_id, chunk_size, total_chunks, status, expire_time;


-- -------------------------------------------------------------------------------------
-- ⑤ 【分片落库】一个分片传完后记一行
--     ON CONFLICT DO UPDATE → 同一分片重复上传（前端重试 / 网络抖动重发）
--     走的是 UPDATE 分支，不会产生第二行，天然幂等
--
--    ⚠️ xmax = 0 判断这次是「插入」还是「更新」：
--       · true  = 新分片 → 可以把 uploaded_chunks +1
--       · false = 覆盖旧分片 → 不能再 +1，否则计数会虚高
--       （用 ⑥ 的 COUNT 刷新法就不需要这个判断，见下）
-- -------------------------------------------------------------------------------------
INSERT INTO t_file_chunk_info
    (file_id, upload_id, file_md5, chunk_number, chunk_path, chunk_size, chunk_md5)
VALUES ((SELECT id FROM t_ai_customer_service_file_storage WHERE upload_id = 'demo-upload-0001'),
        'demo-upload-0001',
        '9e107d9d372bb6826bd81d3542a419d6',
        0,
        '/opt/robot/upload/tmp/demo-upload-0001/0.part',
        10485760,
        '8fa14cdd754f91cc6554c9e71929cce7')
ON CONFLICT (file_id, chunk_number) DO UPDATE
    SET chunk_path  = EXCLUDED.chunk_path,
        chunk_size  = EXCLUDED.chunk_size,
        chunk_md5   = EXCLUDED.chunk_md5
RETURNING id, chunk_number, (xmax = 0) AS "本次是新增分片";

-- 再补两片，凑齐 3 片
INSERT INTO t_file_chunk_info
    (file_id, upload_id, file_md5, chunk_number, chunk_path, chunk_size)
SELECT f.id, 'demo-upload-0001', '9e107d9d372bb6826bd81d3542a419d6',
       g.chunk_number,
       '/opt/robot/upload/tmp/demo-upload-0001/' || g.chunk_number || '.part',
       10485760
FROM t_ai_customer_service_file_storage f
CROSS JOIN (VALUES (1), (2)) AS g(chunk_number)
WHERE f.upload_id = 'demo-upload-0001'
ON CONFLICT (file_id, chunk_number) DO UPDATE
    SET chunk_size = EXCLUDED.chunk_size;


-- -------------------------------------------------------------------------------------
-- ⑥ 【刷新已上传分片计数】
--     以分片表为准做 COUNT，比「原子自增 +1」更抗错：
--     重复上传、手工补数据、服务重启中断，自增都会数错，COUNT 永远是对的。
--
--     代价：一次 index-only scan（走 uk_file_chunk_upload_number），1000 片也就毫秒级。
-- -------------------------------------------------------------------------------------
UPDATE t_ai_customer_service_file_storage f
SET uploaded_chunks = (SELECT COUNT(*) FROM t_file_chunk_info c WHERE c.file_id = f.id)
WHERE f.upload_id = 'demo-upload-0001';

SELECT upload_id, total_chunks, uploaded_chunks, status
FROM t_ai_customer_service_file_storage
WHERE upload_id = 'demo-upload-0001';


-- -------------------------------------------------------------------------------------
-- ⑦ 【合并前校验】三个条件全过才能合并
--     ① 已传分片数 = 总分片数
--     ② 最大分片号 = 总分片数 - 1（没有洞）
--     ③ 最小分片号 = 0（从头开始）
--     只查 ① 是不够的：分片号乱序/缺失时 COUNT 也会对上但合并出来的文件是错的
-- -------------------------------------------------------------------------------------
SELECT f.upload_id,
       f.total_chunks,
       COUNT(c.id)              AS "已传分片",
       MIN(c.chunk_number)     AS "最小分片号",
       MAX(c.chunk_number)     AS "最大分片号",
       (COUNT(c.id) = f.total_chunks
        AND MIN(c.chunk_number) = 0
        AND MAX(c.chunk_number) = f.total_chunks - 1) AS "可以合并"
FROM t_ai_customer_service_file_storage f
LEFT JOIN t_file_chunk_info c ON c.file_id = f.id
WHERE f.upload_id = 'demo-upload-0001'
GROUP BY f.id, f.upload_id, f.total_chunks;


-- -------------------------------------------------------------------------------------
-- ⑧ 【合并成功】落业务表 + 回写会话（一条语句搞定，事务里执行）
--     · 业务表 status=0 待处理 → 后端异步线程接着走向量化
--     · file_path 用「内容寻址」命名：{md5前2位}/{md5第3-4位}/{md5}.{ext}
--       → 同一份内容天然落在同一个路径，秒传时直接复用，不用重复存盘
--     · file_md5 写进去 → 秒传索引就绪
--
--    ⚠️ file_hash 存 SHA-256（VARCHAR(64)），与 file_md5 是两回事，别混
-- -------------------------------------------------------------------------------------
WITH merged AS (
    INSERT INTO t_ai_customer_service_md_storage
        (original_file_name, new_file_name, file_path, file_size,
         file_hash, file_md5, status, kb_id, user_id)
    VALUES ('产品说明手册.zip',
            '产品说明手册_9e107d9d.zip',
            '/opt/robot/knowledge/9e/10/9e107d9d372bb6826bd81d3542a419d6.zip',
            31457280,
            'e3b0c44298fc1c149afbf4c8996fb92427ae41e4649b934ca495991b7852b855',
            '9e107d9d372bb6826bd81d3542a419d6',
            0,                            -- 0 = 待处理（等异步向量化）
            NULL,
            1)
    RETURNING id
)
UPDATE t_ai_customer_service_file_storage f
SET status        = 3,                                  -- 3 = 已完成（合并成功，文件已入库）
    file_path     = '/opt/robot/knowledge/9e/10/9e107d9d372bb6826bd81d3542a419d6.zip',
    file_ext      = 'zip',
    md_storage_id = (SELECT id FROM merged),
    error_msg     = NULL
WHERE f.upload_id = 'demo-upload-0001'
RETURNING f.id, f.upload_id, f.status, f.md_storage_id, f.file_path;


-- -------------------------------------------------------------------------------------
-- ⑨ 【合并失败】MD5 校验没过 / 磁盘 IO 异常 / 文件被篡改
--     状态置 4，并把原因记进 error_msg，前端能看到「为什么失败」
--     ⚠️ 这个标记必须写在【独立事务】里 —— 外层事务回滚会把它一起回滚掉，
--        会话就永远停在「上传中」，一直占着唯一索引 uk_file_storage_active_md5 的坑位。
-- -------------------------------------------------------------------------------------
UPDATE t_ai_customer_service_file_storage
SET status    = 4,
    error_msg = '合并后MD5校验不一致：期望 9e107d9d372bb6826bd81d3542a419d6'
WHERE upload_id = 'demo-upload-0001'
  AND status IN (0, 1)
RETURNING upload_id, status, error_msg;


-- =====================================================================================
--  第二部分 · 清理与统计
-- =====================================================================================

-- -------------------------------------------------------------------------------------
-- ⑩ 【清理过期会话】定时任务（每 10 分钟一轮，见 app.customer-service.chunk-cleanup-interval-ms）
--     超过 expire_time 还没传完的会话 → 【直接删行】
--     ⚠️ 不是「置为已过期」：代码里没有「已过期」这个状态，
--        清理任务是 deleteById（见 FileChunkCleanupService#cleanupExpired）。
--        分片记录随外键 CASCADE 一起清掉；磁盘上的分片文件要另外删（数据库管不到文件系统）。
-- -------------------------------------------------------------------------------------
DELETE FROM t_ai_customer_service_file_storage
WHERE status IN (0, 1)
  AND deleted = FALSE
  AND expire_time < CURRENT_TIMESTAMP
RETURNING upload_id, file_name, expire_time;

-- 分片记录随外键自动级联删除（不用手写 DELETE）
SELECT COUNT(*) AS "残留分片记录"
FROM t_file_chunk_info
WHERE upload_id = 'demo-upload-0001';


-- -------------------------------------------------------------------------------------
-- ⑪ 【上传看板】各状态会话数 + 已完成文件数
--     ⚠️ 上传会话的状态语义（enums/AiCustomerServiceFileStatusEnum）：
--        0 上传中 / 1 待处理(预留) / 2 向量化中(预留) / 3 已完成 / 4 失败
--        ——【没有】「合并中」「已过期」这两个状态。
-- -------------------------------------------------------------------------------------
SELECT '上传中' AS "状态", COUNT(*) AS "数量"
FROM t_ai_customer_service_file_storage WHERE status = 0 AND deleted = FALSE
UNION ALL SELECT '已完成', COUNT(*) FROM t_ai_customer_service_file_storage WHERE status = 3 AND deleted = FALSE
UNION ALL SELECT '失败',   COUNT(*) FROM t_ai_customer_service_file_storage WHERE status = 4 AND deleted = FALSE
UNION ALL SELECT '业务文件(已向量化)', COUNT(*) FROM t_ai_customer_service_md_storage WHERE status = 2 AND deleted = FALSE
ORDER BY 1;


-- -------------------------------------------------------------------------------------
-- ⑫ 【秒传命中统计】同一个 MD5 被上传过几次 → 命中秒传省了多少流量
-- -------------------------------------------------------------------------------------
SELECT m.file_md5,
       COUNT(*)                                   AS "上传次数",
       MAX(m.create_time)                         AS "最近一次",
       (SELECT COUNT(*) FROM t_ai_customer_service_file_storage f
        WHERE f.file_md5 = m.file_md5)            AS "上传会话数"
FROM t_ai_customer_service_md_storage m
WHERE m.file_md5 IS NOT NULL
  AND m.deleted = FALSE
GROUP BY m.file_md5
HAVING COUNT(*) > 1
ORDER BY COUNT(*) DESC;


-- -------------------------------------------------------------------------------------
-- ⑬ 【清理演示数据】跑完上面这些，手动清一下
-- -------------------------------------------------------------------------------------
-- DELETE FROM t_ai_customer_service_file_storage WHERE upload_id = 'demo-upload-0001';
--   （分片记录由外键 CASCADE 自动删）
-- DELETE FROM t_ai_customer_service_md_storage
--   WHERE file_md5 = '9e107d9d372bb6826bd81d3542a419d6';


-- =====================================================================================
--  文末 · MyBatis-Plus / MyBatis 参数化写法模板（全部注释，不会被执行）
--
--  ⚠️ 上面演示的是「能直接跑」的裸 SQL；业务代码里一律用参数化写法，
--     下面的模板与后端 Mapper 一一对应。
-- =====================================================================================
--
--  ① 秒传探测
--  @Select("""
--         SELECT id, original_file_name, file_path, file_size, kb_id, status, vector_count
--           FROM t_ai_customer_service_md_storage
--          WHERE file_md5 = #{fileMd5}
--            AND kb_id IS NOT DISTINCT FROM #{kbId}
--            AND status = 2
--            AND deleted = FALSE
--          ORDER BY id DESC
--          LIMIT 1
--        """)
--  MdStorageDO selectInstantHit(@Param("fileMd5") String fileMd5,
--                               @Param("kbId") Long kbId);
--
--  ①b 在途业务记录（同一内容正在处理中 → 提示等待，别重传）
--  @Select("""
--         SELECT id, original_file_name, status, update_time
--           FROM t_ai_customer_service_md_storage
--          WHERE file_md5 = #{fileMd5}
--            AND kb_id IS NOT DISTINCT FROM #{kbId}
--            AND status IN (0, 1, 3)
--            AND deleted = FALSE
--          ORDER BY id DESC
--          LIMIT 1
--        """)
--  MdStorageDO selectProcessingHit(@Param("fileMd5") String fileMd5,
--                                  @Param("kbId") Long kbId);
--
--  ③ 续传探测
--  @Select("""
--         SELECT id, upload_id, file_name, file_size, chunk_size, total_chunks,
--                uploaded_chunks, status, expire_time
--           FROM t_ai_customer_service_file_storage
--          WHERE file_md5 = #{fileMd5}
--            AND kb_id IS NOT DISTINCT FROM #{kbId}
--            AND status IN (0, 1)
--            AND deleted = FALSE
--          ORDER BY id DESC
--          LIMIT 1
--        """)
--  FileStorageDO selectActiveSession(@Param("fileMd5") String fileMd5,
--                                    @Param("kbId") Long kbId);
--
--  ④ 已上传分片号（断点续传）
--  @Select("SELECT chunk_number FROM t_file_chunk_info WHERE file_id = #{fileId} ORDER BY chunk_number")
--  List<Integer> selectUploadedChunkNumbers(@Param("fileId") Long fileId);
--
--  ⑤ 新建会话（upload_id 由服务端生成）
--  @Insert("""
--         INSERT INTO t_ai_customer_service_file_storage
--              (upload_id, file_name, file_md5, file_ext, file_size,
--               chunk_size, total_chunks, status, kb_id, user_id)
--         VALUES (#{uploadId}, #{fileName}, #{fileMd5}, #{fileExt}, #{fileSize},
--                 #{chunkSize}, #{totalChunks}, 0, #{kbId}, #{userId})
--        """)
--  int insertSession(FileStorageDO entity);
--
--  ⑥ 分片落库（幂等 UPSERT）
--  @Insert("""
--         INSERT INTO t_file_chunk_info
--              (file_id, upload_id, file_md5, chunk_number, chunk_path, chunk_size, chunk_md5)
--         VALUES (#{fileId}, #{uploadId}, #{fileMd5}, #{chunkNumber}, #{chunkPath},
--                 #{chunkSize}, #{chunkMd5})
--         ON CONFLICT (file_id, chunk_number) DO UPDATE
--             SET chunk_path = EXCLUDED.chunk_path,
--                 chunk_size = EXCLUDED.chunk_size,
--                 chunk_md5  = EXCLUDED.chunk_md5
--        """)
--  int upsertChunk(FileChunkDO entity);
--
--  ⑦ 刷新已上传分片计数（以分片表为准）
--  @Update("""
--         UPDATE t_ai_customer_service_file_storage f
--            SET uploaded_chunks = (SELECT COUNT(*) FROM t_file_chunk_info c WHERE c.file_id = f.id)
--          WHERE f.id = #{fileId}
--        """)
--  int refreshUploadedChunks(@Param("fileId") Long fileId);
--
--  ⑧ 合并前校验
--  @Select("""
--         SELECT COUNT(c.id) AS cnt, MIN(c.chunk_number) AS minNo, MAX(c.chunk_number) AS maxNo
--           FROM t_file_chunk_info c
--          WHERE c.file_id = #{fileId}
--        """)
--  ChunkStatDO countChunks(@Param("fileId") Long fileId);
--
--  ⑨ 合并成功：业务表 + 回写会话（一条语句，事务内）
--     ⚠️ status = 3（已完成），不是 2 —— 码值见 enums/AiCustomerServiceFileStatusEnum
--  @Update("""
--         WITH merged AS (
--             INSERT INTO t_ai_customer_service_md_storage
--                  (original_file_name, new_file_name, file_path, file_size,
--                   file_hash, file_md5, status, kb_id, user_id)
--             VALUES (#{fileName}, #{newFileName}, #{filePath}, #{fileSize},
--                     #{fileHash}, #{fileMd5}, 0, #{kbId}, #{userId})
--             RETURNING id
--         )
--         UPDATE t_ai_customer_service_file_storage f
--            SET status = 3, file_path = #{filePath}, md_storage_id = (SELECT id FROM merged),
--                error_msg = NULL
--          WHERE f.id = #{fileId}
--        """)
--  int markMerged(@Param("fileId") Long fileId, @Param("fileName") String fileName,
--                 @Param("newFileName") String newFileName, @Param("filePath") String filePath,
--                 @Param("fileSize") Long fileSize, @Param("fileHash") String fileHash,
--                 @Param("fileMd5") String fileMd5, @Param("kbId") Long kbId,
--                 @Param("userId") Long userId);
--
--  ⑩ 合并失败
--     ⚠️ status = 4（失败）。这个标记必须写在【独立事务】里：
--        外层事务回滚会把它一起回滚掉，会话永远停在「上传中」，
--        一直占着唯一索引 uk_file_storage_active_md5 的坑位。
--  @Update("""
--         UPDATE t_ai_customer_service_file_storage
--            SET status = 4, error_msg = #{errorMsg}
--          WHERE id = #{fileId} AND status IN (0, 1)
--        """)
--  int markFailed(@Param("fileId") Long fileId, @Param("errorMsg") String errorMsg);
--
--  ⑪ 清理过期会话（定时任务）
--     ⚠️ 清理是【删行】，不是「置状态」—— 代码里没有「已过期」这个状态
--  @Select("""
--         SELECT id, upload_id FROM t_ai_customer_service_file_storage
--          WHERE status IN (0, 1) AND deleted = FALSE AND expire_time < CURRENT_TIMESTAMP
--        """)
--  List<FileStorageDO> selectExpiredSessions();
--
--  ⚠️ 下面这段是【早期设计里的写法】，本项目最终没这么实现，别照抄：
--    · 「CAS 推进合并状态」—— 实际代码没有中间态「合并中」，
--      合并成功直接 0 → 3，合并失败 0 → 4（见 AiCustomerServiceFileStorageMapper#markMerged / #markFailed）
--    · 「标记会话过期」—— 实际是 deleteById（见 FileChunkCleanupService#cleanupExpired）
--
--  ⑫ CAS 推进合并状态（防止并发重复合并）—— ⚠️ 本项目未采用
--  @Update("""
--         UPDATE t_ai_customer_service_file_storage
--            SET status = #{toStatus}
--          WHERE id = #{fileId} AND status = #{fromStatus}
--        """)
--  int compareAndSetStatus(@Param("fileId") Long fileId,
--                          @Param("fromStatus") int fromStatus,
--                          @Param("toStatus") int toStatus);
--
--  ⑬ 标记会话过期（清理任务用）—— ⚠️ 本项目未采用，实际是删行
--  @Update("""
--         UPDATE t_ai_customer_service_file_storage
--            SET status = 4, error_msg = '上传超时，会话已过期'
--          WHERE id = #{fileId}
--        """)
--  int markExpired(@Param("fileId") Long fileId);
--
--  ⑭ 按分片号升序取分片路径（合并时按这个顺序拼接）
--  @Select("SELECT chunk_path FROM t_file_chunk_info WHERE file_id = #{fileId} ORDER BY chunk_number")
--  List<String> selectChunkPaths(@Param("fileId") Long fileId);
--
--  ⑮ 统计已上传分片数（比 uploaded_chunks 冗余列权威）
--  @Select("SELECT COUNT(*) FROM t_file_chunk_info WHERE file_id = #{fileId}")
--  int countByFileId(@Param("fileId") Long fileId);
-- =====================================================================================
