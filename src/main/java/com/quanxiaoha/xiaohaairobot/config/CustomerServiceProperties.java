package com.quanxiaoha.xiaohaairobot.config;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.stereotype.Component;

/**
 * AI 智能客服的配置 —— 对应 {@code app.customer-service.*}。
 *
 * <p>⚠️ 用 {@code @ConfigurationProperties} 而不是 {@code @Value}:这里有一堆值要配,
 * {@code @Value} 得在每个用到的地方都写一遍 {@code ${...}} 占位符,漏一个就是启动时报错
 * (占位符没配会原样留在字符串里,更难查)。
 */
@Component
@ConfigurationProperties(prefix = "app.customer-service")
public class CustomerServiceProperties {

    /**
     * Markdown 问答文件的存储根目录。
     *
     * <p>相对路径按<b>进程工作目录</b>解析(和项目里其它落盘路径一个规矩,
     * 见 {@code app.media.storage-path} / {@code app.feedback.storage-path})。
     *
     * <p>⚠️ 库里存的是<b>相对这个根目录</b>的路径,换机器、换部署目录时只要改这一处配置,
     * 库里那些记录不用动。
     */
    private String mdStoragePath = "./data/customer-service/md";

    /**
     * 分片文件的存储根目录 —— 大文件切出来的那些碎片存在这儿。
     *
     * <p>⚠️ <b>和 {@code mdStoragePath} 分开放</b>:合并好的知识文件是「长期资产」,
     * 分片是「临时垃圾」(合并成功后立刻清掉)。混在一个目录里,清理时容易把知识文件也删了。
     *
     * <p>⚠️ 相对路径按<b>进程工作目录</b>解析(和项目里其它落盘路径一个规矩)。
     */
    private String chunkStoragePath = "./data/customer-service/chunks";

    /**
     * 分片上传会话的过期时间(小时)—— 超过这个时间没传完的会话会被清理任务回收。
     *
     * <p>⚠️ <b>别设太短</b>:用户可能切好片、排队等着传,中途离开电脑几个小时,
     * 回来发现会话被清了 → 分片白传。默认 24 小时。
     */
    private int chunkExpireHours = 24;

    /**
     * 清理过期上传会话的间隔(毫秒)—— 多久扫一次。
     *
     * <p>⚠️ <b>不用太频繁</b>:清理只是删几个目录,十分钟一轮足够。
     */
    private long chunkCleanupIntervalMs = 600_000L;

    /**
     * 孤儿分片目录的宽限期(分钟)—— 最近这么长时间内被动过的目录不动。
     *
     * <p>⚠️ <b>为什么要有宽限期</b>:会话行是在事务里写的,分片文件是在事务提交<b>之前</b>落盘的 ——
     * 那一刻目录已经存在、行还没提交,扫目录时查不到这行,会被误判成孤儿。
     * 传一片就刷新一次目录的修改时间,所以「很久没动过」= 「真的没人管了」。
     *
     * <p>取值只要大于「一次分片上传请求」的耗时就行(分钟级足够);
     * 但也别设成 0 —— 那样正在进行的上传会被误删。
     */
    private int chunkOrphanGraceMinutes = 60;

    /**
     * 单个文件的大小上限(字节)—— 默认 10MB。
     *
     * <p>⚠️ 这个上限要<b>比</b> {@code spring.servlet.multipart.max-file-size} 小:
     * 容器先拦下来的话抛的是 {@code MaxUploadSizeExceededException},用户只看到一句笼统的
     * 「上传失败」;留一点余量,让应用层这层的检查先命中,给出「文件超过 10MB 上限」这种
     * 能照着改的提示。
     */
    private long maxFileSize = 10L * 1024 * 1024;

    /** 向量化(embedding)的配置 */
    private Embedding embedding = new Embedding();

    /** 切分 + 异步向量化的配置 */
    private Vectorize vectorize = new Vectorize();

    /**
     * 客服问答的温度值 —— 默认 {@code 0}(教程里也是这个建议)。
     *
     * <p>⚠️ 客服场景要的是「同一个问题给出同一个答案」:温度越高模型越自由发挥,
     * 同一个问题问两次可能得到不一样的答案 —— 客服最怕的就是「上次说能退,这次说不能退」。
     *
     * <p>前端可以在请求里单独指定(见 {@code CustomerChatReqVO#temperature}),不传就用这个值。
     */
    private double temperature = 0.0D;

    public String getMdStoragePath() {
        return mdStoragePath;
    }

    public void setMdStoragePath(String mdStoragePath) {
        this.mdStoragePath = mdStoragePath;
    }

    public String getChunkStoragePath() {
        return chunkStoragePath;
    }

    public void setChunkStoragePath(String chunkStoragePath) {
        this.chunkStoragePath = chunkStoragePath;
    }

    public int getChunkExpireHours() {
        return chunkExpireHours;
    }

    public void setChunkExpireHours(int chunkExpireHours) {
        this.chunkExpireHours = chunkExpireHours;
    }

    public long getChunkCleanupIntervalMs() {
        return chunkCleanupIntervalMs;
    }

    public void setChunkCleanupIntervalMs(long chunkCleanupIntervalMs) {
        this.chunkCleanupIntervalMs = chunkCleanupIntervalMs;
    }

    public int getChunkOrphanGraceMinutes() {
        return chunkOrphanGraceMinutes;
    }

    public void setChunkOrphanGraceMinutes(int chunkOrphanGraceMinutes) {
        this.chunkOrphanGraceMinutes = chunkOrphanGraceMinutes;
    }

    public long getMaxFileSize() {
        return maxFileSize;
    }

    public void setMaxFileSize(long maxFileSize) {
        this.maxFileSize = maxFileSize;
    }

    public Embedding getEmbedding() {
        return embedding;
    }

    public void setEmbedding(Embedding embedding) {
        this.embedding = embedding;
    }

    public Vectorize getVectorize() {
        return vectorize;
    }

    public void setVectorize(Vectorize vectorize) {
        this.vectorize = vectorize;
    }

    public double getTemperature() {
        return temperature;
    }

    public void setTemperature(double temperature) {
        this.temperature = temperature;
    }

    /**
     * 向量化服务(embedding)的配置 —— 对应 {@code app.customer-service.embedding.*}。
     *
     * <p>⚠️ <b>{@code dimensions} 必须和 {@code t_vector_store.embedding} 列的真实维度一致</b>:
     * 对不上时插入向量会直接报 "expected N dimensions, not M"。
     * 应用启动时会拿库里的真实维度核对一遍,对不上直接启动失败(见 {@code VectorStoreDimensionCheck})——
     * 总比等到第一份文件向量化时才炸出来强。
     */
    public static class Embedding {

        /**
         * 用哪个 provider 做向量化 —— {@code bailian}(阿里云百炼,默认)或 {@code minimax}。
         *
         * <p>⚠️ <b>换 provider 就得换数据库列的维度</b>:
         * 百炼 {@code text-embedding-v3} 是 1024 维,MiniMax {@code embo-01} 是 1536 维(还不支持降维)。
         *
         * <p>⚠️ <b>两个 provider 不能同时用</b>:向量维度不一样,混着写进同一列会炸。
         */
        private String provider = "bailian";

        /**
         * embedding 服务的根地址。
         *
         * <p>⚠️ 和 chat 模型的 base-url <b>不是一回事</b>:chat 走各自的兼容端点,
         * embedding 走百炼的 {@code /compatible-mode/v1/embeddings}
         * (或者 MiniMax 原生的 {@code /v1/embeddings})。
         */
        private String baseUrl = "https://dashscope.aliyuncs.com/compatible-mode/v1";

        /**
         * API key —— 留空就借 {@code app.models.<provider>.api-key} 的那个。
         *
         * <p>⚠️ <b>借用的方向只有这一个</b>:向量没配 key 就借聊天的 key,
         * <b>反过来绝不成立</b> —— 配给向量的 key 不许拿去调聊天模型
         * (向量模型的配额、计费、权限都是单独的)。
         */
        private String apiKey = "";

        /** 模型 ID(百炼:text-embedding-v3 / text-embedding-v4;MiniMax:embo-01) */
        private String model = "text-embedding-v3";

        /** 向量维度 —— 必须和数据库列一致(百炼只允许 64/128/256/512/768/1024) */
        private int dimensions = 1024;

        /**
         * 一次最多送多少条文本去向量化。
         *
         * <p>⚠️ <b>别超过厂商的单请求上限</b>:阿里云百炼 {@code text-embedding-v3} 实测
         * <b>最多 10 条</b>(11 条直接 HTTP 400,整批一条向量都拿不到)。
         * 配大了不会「慢一点」,而是<b>整份文件直接失败</b>。
         *
         * <p>⚠️ 万一还是配超了也不会炸:embedding 客户端会按厂商上限自动切成几批
         * (见 {@code EmbeddingClient#maxBatchSize()})。这里配的只是「我们一轮送多少条」,
         * 顺便让心跳更勤快(每批碰一下 {@code update_time})。
         */
        private int batchSize = 10;

        /** 调用超时(秒)—— embedding 比 chat 快,但厂商偶尔会慢 */
        private int timeoutSeconds = 60;

        public String getProvider() {
            return provider;
        }

        public void setProvider(String provider) {
            this.provider = provider;
        }

        public String getBaseUrl() {
            return baseUrl;
        }

        public void setBaseUrl(String baseUrl) {
            this.baseUrl = baseUrl;
        }

        public String getApiKey() {
            return apiKey;
        }

        public void setApiKey(String apiKey) {
            this.apiKey = apiKey;
        }

        public String getModel() {
            return model;
        }

        public void setModel(String model) {
            this.model = model;
        }

        public int getDimensions() {
            return dimensions;
        }

        public void setDimensions(int dimensions) {
            this.dimensions = dimensions;
        }

        public int getBatchSize() {
            return batchSize;
        }

        public void setBatchSize(int batchSize) {
            this.batchSize = batchSize;
        }

        public int getTimeoutSeconds() {
            return timeoutSeconds;
        }

        public void setTimeoutSeconds(int timeoutSeconds) {
            this.timeoutSeconds = timeoutSeconds;
        }
    }

    /**
     * 切分 + 异步向量化的配置 —— 对应 {@code app.customer-service.vectorize.*}。
     */
    public static class Vectorize {

        /**
         * 开关。关掉时上传的文件一直停在「待处理」,不会有向量入库。
         *
         * <p>⚠️ 生产环境建议<b>按需打开</b>:embedding 是<b>按量计费</b>的,
         * 而且每个文件都要等它跑完才进得了检索。
         */
        private boolean enabled = true;

        /** 轮询间隔(毫秒)—— 多久去领一次待处理的文件 */
        private long pollIntervalMs = 15_000L;

        /** 一轮最多领几个任务(领太多会占着线程池) */
        private int taskBatchSize = 2;

        /**
         * 「向量化中」卡多久算超时(秒)—— 超时的会被放回待处理重新排队。
         *
         * <p>⚠️ <b>进程在处理中被杀掉</b>(发版 / 重启 / OOM)时,这一行会永远卡在「向量化中」:
         * 轮询只挑「待处理」的,谁也不会再碰它 —— 文件永远进不了检索,
         * 前端只看到一句「向量化中」,没人知道它已经卡死了。
         *
         * <p>取值要<b>大于正常处理一个文件的最长时间</b>,不然会抢走别的实例正在处理的任务。
         * 默认 5 分钟:切分 + 向量化一个几 MB 的文件,正常是几秒到几十秒。
         */
        private long staleTaskSeconds = 300L;

        /**
         * 单个 chunk 的目标大小(<b>token 数</b>)。
         *
         * <p>⚠️ 按 token 而不是字符:embedding 模型的上限本来就是 token,
         * 而且不同语言「一个字符 = 几个 token」差得很远(中文约 1 字 1 token,英文约 4 字符 1 token)。
         * 中文知识库按 500 token ≈ 500 字,数值不用改。
         */
        private int chunkTokens = 500;

        /**
         * 相邻 chunk 的重叠字符数。
         *
         * <p>⚠️ <b>别设成 0</b>:用户的问句常落在两块之间(比如「那退款呢」正好接在上一段的末尾),
         * 不重叠就有一半的概率检索不到那段。重叠一小段(几十到一百字)能显著提高召回。
         */
        private int chunkOverlapChars = 80;

        /** 小于这个字符数的 chunk 会被并回前一块(避免碎块) */
        private int minChunkChars = 50;

        /** 检索时取几条 */
        private int topK = 5;

        /**
         * 余弦距离阈值 —— 超过这个值的命中<b>直接丢掉</b>,不喂给模型。
         *
         * <p>⚠️ <b>为什么要有阈值</b>:向量检索<b>永远</b>会返回 top-k,哪怕一条都不相关
         * (「北京今天天气怎么样」在只有 4 条知识的库里也会返回 4 条,距离 0.98~1.01)。
         * 把这些不相关的块塞进提示词,模型会拿它们当答案依据 —— 编出来的答案还带着
         * 「据知识库」的样子,比老实说「没查到」危险得多。
         *
         * <p>余弦距离越小越像(0 = 完全相同),0.4 相当于「相似度 ≥ 0.6」。
         * ⚠️ <b>这个数跟着 embedding 模型走</b>,实测(百炼 text-embedding-v3):
         * 问得对的那块 0.13~0.24、同一问题里问不着的块 0.43~0.56、
         * 完全无关的问题 0.58 起 —— 0.4 正好落在中间的缝隙里。
         * 换模型或换语料风格都要重新量一遍。
         */
        private double maxDistance = 0.4D;

        public boolean isEnabled() {
            return enabled;
        }

        public void setEnabled(boolean enabled) {
            this.enabled = enabled;
        }

        public long getPollIntervalMs() {
            return pollIntervalMs;
        }

        public void setPollIntervalMs(long pollIntervalMs) {
            this.pollIntervalMs = pollIntervalMs;
        }

        public int getTaskBatchSize() {
            return taskBatchSize;
        }

        public long getStaleTaskSeconds() {
            return staleTaskSeconds;
        }

        public void setStaleTaskSeconds(long staleTaskSeconds) {
            this.staleTaskSeconds = staleTaskSeconds;
        }

        public void setTaskBatchSize(int taskBatchSize) {
            this.taskBatchSize = taskBatchSize;
        }

        public int getChunkTokens() {
            return chunkTokens;
        }

        public void setChunkTokens(int chunkTokens) {
            this.chunkTokens = chunkTokens;
        }

        public int getChunkOverlapChars() {
            return chunkOverlapChars;
        }

        public void setChunkOverlapChars(int chunkOverlapChars) {
            this.chunkOverlapChars = chunkOverlapChars;
        }

        public int getMinChunkChars() {
            return minChunkChars;
        }

        public void setMinChunkChars(int minChunkChars) {
            this.minChunkChars = minChunkChars;
        }

        public int getTopK() {
            return topK;
        }

        public double getMaxDistance() {
            return maxDistance;
        }

        public void setMaxDistance(double maxDistance) {
            this.maxDistance = maxDistance;
        }

        public void setTopK(int topK) {
            this.topK = topK;
        }
    }
}
