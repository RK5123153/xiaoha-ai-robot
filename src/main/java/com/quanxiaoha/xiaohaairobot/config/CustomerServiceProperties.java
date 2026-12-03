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

    /** Elasticsearch(关键词召回那一路)的配置 */
    private Elasticsearch elasticsearch = new Elasticsearch();

    /** 检索策略(混合检索的开关 / 每路候选深度 / RRF 常数) */
    private Retrieval retrieval = new Retrieval();

    /** Rerank 重排序(Cross-Encoder 精排)的配置 */
    private Rerank rerank = new Rerank();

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

    public Elasticsearch getElasticsearch() {
        return elasticsearch;
    }

    public void setElasticsearch(Elasticsearch elasticsearch) {
        this.elasticsearch = elasticsearch;
    }

    public Retrieval getRetrieval() {
        return retrieval;
    }

    public void setRetrieval(Retrieval retrieval) {
        this.retrieval = retrieval;
    }

    public Rerank getRerank() {
        return rerank;
    }

    public void setRerank(Rerank rerank) {
        this.rerank = rerank;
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
         *
         * <p>⚠️ <b>别只追求「块越小越好」</b>:块切得太碎,答案会被拦腰截断
         * (「Vite 4、Ant Design Vue、Tailwindcss……」这种清单被切一半,
         * 那一半就不知道它说的是哪个项目)。而且块大小和检索效果<b>不是单调关系</b> ——
         * 800 / 400 / 250 三档实测,排第一的距离是 0.4892 / 0.5060 / 0.4925,
         * 并没有随着块变小而持续下降。默认值 500 是权衡过的,改之前先用自己的语料量一遍。
         */
        private int chunkTokens = 500;

        /**
         * 要不要启用 <b>Token 切分</b>(把超长的一节按 token 拆成几块)。
         *
         * <p>关掉之后:<b>一节 = 一块</b>,只保留按标题 / {@code ---} 的结构化切分。
         * 那是「不做 Token 切分」的对照组 —— 拿它跟开着的时候比,
         * 才能知道 Token 切分到底有没有帮上忙(而不是凭感觉觉得「切了总比不切强」)。
         *
         * <p>⚠️ <b>改这个开关要重新切分才生效</b>:已经入库的向量是按老参数切出来的,
         * 光改配置不管用(见 {@code CustomerService#reVectorize})。
         */
        private boolean tokenSplitEnabled = true;

        /**
         * 块内按标点截断时,允许的最小块字符数 —— <b>0 = 按 {@link #chunkTokens} 自动折半</b>。
         *
         * <p>⚠️ <b>这个值和块大小的单位对不上,是最容易踩的坑</b>:
         * 框架的 {@code TokenTextSplitter} 里,块的大小按 <b>token</b> 算,
         * 而这个阈值按 <b>字符</b> 算 —— 框架的默认阈值是 350 字符。
         * 块比阈值还短的时候(比如把 chunk-tokens 调到 250),
         * 框架<b>根本不会在标点处断</b>,只能按 token 的硬边界切开 ——
         * 「Vite 4、Ant Design Vue、Tailwindcss……」这种清单就被拦腰截断了。
         *
         * <p>所以默认让它跟着块大小走(折半):块还没攒到半个块长之前不许切,
         * 之后优先切在最近的标点上。
         *
         * <p>⚠️ 手动配的话<b>最多只能让切分更碎</b>:代码里会把它夹到「半个块大小」,
         * 配得再大也不会生效 —— 那样标点截断就静默失效了(不报错,只是块被切得越来越生硬)。
         */
        private int minChunkSizeChars = 0;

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
         * 余弦距离的<b>绝对</b>门槛 —— 超过这个值的命中<b>直接丢掉</b>,不喂给模型。
         *
         * <p>⚠️ <b>为什么要有门槛</b>:向量检索<b>永远</b>会返回 top-k,哪怕一条都不相关
         * (「北京今天天气怎么样」在只有 4 条知识的库里也会返回 4 条,距离 0.98~1.01)。
         * 把这些不相关的块塞进提示词,模型会拿它们当答案依据 —— 编出来的答案还带着
         * 「据知识库」的样子,比老实说「没查到」危险得多。
         *
         * <p>余弦距离越小越像(0 = 完全相同)。
         * ⚠️ <b>这个数跟着 embedding 模型和语料走,必须实测</b>。
         * 本项目知识库(百炼 text-embedding-v3)实测:
         * <pre>
         *   问得对的那块                          0.13 ~ 0.37
         *   沾点边的(问爬虫,库里只有磁盘/排序)      0.46
         *   完全无关的(北京今天天气)              0.64 起
         * </pre>
         * 0.4 正好卡在「对得上」和「沾边」之间 —— 这就是它的来历。
         *
         * <p>⚠️ <b>它和 {@link #distanceMargin} 是分工,不是重复</b>:
         * <ul>
         *   <li><b>绝对门槛</b>管「完全问不着」的 —— 固定值,靠实测定;</li>
         *   <li><b>相对门槛</b>管「问到了,但混进来几条挨边的」 ——
         *       拿「这次最好的那条」当尺子,门槛跟着语料自己适应。</li>
         * </ul>
         */
        private double maxDistance = 0.4D;

        /**
         * 余弦距离的<b>相对</b>门槛 —— 比「这次最好的那条命中」差这么多的一律丢掉。
         *
         * <p>⚠️ <b>为什么要有它</b>:绝对门槛是固定值,可「相关」的距离在不同语料上差很多
         * (长文档切出来的块,问得对的那块可能就在 0.3~0.45;短问答则更低),
         * 一个固定值要么拦掉对的、要么放进来一堆错的。
         * 拿最相关的当尺子,门槛就跟着语料、跟着 embedding 模型自己适应了。
         *
         * <p>⚠️ <b>取值大了会漏内容</b>:问得准的时候(最好那条 0.125),
         * 0.12 的门槛会把 0.25 那条(<b>也</b>相关)一起拦掉 ——
         * 这正是「回答不完整」的成因之一。
         * 0.12 是在「多给几条相关的」和「别混进一堆不相关的」之间取的折中:
         * 本项目实测,问得准的那几块彼此相差 0.05~0.07(留在门槛内),
         * 差到 0.12 以上的就基本是「同一个库里别的话题」了。
         *
         * <p>⚠️ <b>设成 0 就等于关掉</b>(只留绝对门槛)。
         */
        private double distanceMargin = 0.12D;

        /**
         * 同一个小节最多保留几条 —— 防止「一个长问答的碎片」把 top-k 全占了。
         *
         * <p>⚠️ <b>为什么要有它</b>:一节长内容会被切成好几块(见 {@code MarkdownChunker}),
         * 这几块的<b>标题路径一模一样</b>(面包屑)。问题里出现了那个标题的词时,
         * 这几块会一起挤进前几名 —— 别的知识点根本没机会露头。
         * 表现就是「知识库里明明有答案,回答却漏了一截」。
         *
         * <p>⚠️ <b>这是偏好,不是硬上限</b>:多样性挑完了还不够数的话,会放开限制再补 ——
         * 宁可多给几条相关的,也不能少给模型知识。
         */
        private int maxChunksPerSection = 2;

        /**
         * 要不要启用<b>关键词召回</b>(精确查询的那一路)。
         *
         * <p>⚠️ <b>什么时候需要它</b>:问题里带型号、错误码这类「一个字都不能差」的词时
         * (「A3052 支持蓝牙吗」「报错 ERR_0x8007 怎么处理」)——
         * 向量检索在这类查询上不可靠(「A3052」和「A3053」的向量几乎重合),
         * 得靠字面匹配兜住。详见 {@code KeywordChunkSearch}。
         *
         * <p>关掉之后检索退回纯向量(行为和以前一样)。
         */
        private boolean keywordRecall = true;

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

        public boolean isTokenSplitEnabled() {
            return tokenSplitEnabled;
        }

        public void setTokenSplitEnabled(boolean tokenSplitEnabled) {
            this.tokenSplitEnabled = tokenSplitEnabled;
        }

        public int getMinChunkSizeChars() {
            return minChunkSizeChars;
        }

        public void setMinChunkSizeChars(int minChunkSizeChars) {
            this.minChunkSizeChars = minChunkSizeChars;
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

        public double getDistanceMargin() {
            return distanceMargin;
        }

        public void setDistanceMargin(double distanceMargin) {
            this.distanceMargin = distanceMargin;
        }

        public int getMaxChunksPerSection() {
            return maxChunksPerSection;
        }

        public void setMaxChunksPerSection(int maxChunksPerSection) {
            this.maxChunksPerSection = maxChunksPerSection;
        }

        public boolean isKeywordRecall() {
            return keywordRecall;
        }

        public void setKeywordRecall(boolean keywordRecall) {
            this.keywordRecall = keywordRecall;
        }

        public void setTopK(int topK) {
            this.topK = topK;
        }
    }

    /**
     * 检索策略 —— 对应 {@code app.customer-service.retrieval.*}。
     *
     * <p><b>这里放的是「融合」相关的旋钮</b>(混合检索的开关、每路捞多深、RRF 的常数),
     * 检索链路的其余参数(距离门槛、BM25 门槛、同节去重)留在各自那一路自己的配置里。
     *
     * <p>⚠️ <b>为什么把「每路捞多深」放在一起</b>:三路捞多深是<b>一组</b>参数 ——
     * 混合检索的效果就取决于它们之间的比例(比如向量捞 20 条、ES 只捞 5 条,
     * 那 ES 那一路的第 6 名以后根本没有机会参与融合)。
     * 拆到三个地方去配,调的时候根本对不上号。
     */
    public static class Retrieval {

        /**
         * 混合检索总开关 —— 关掉之后检索退回<b>纯向量</b>(关键词那两路整个不参与)。
         *
         * <p>⚠️ <b>这是「优化前 / 优化后」的对照组开关</b>:把它改回 {@code false}
         * 重启,就能拿同一个问题对比「纯向量」和「混合检索」两个版本的回答,
         * 才知道混合检索到底帮上了忙,还是只是看起来更热闹。
         *
         * <p>⚠️ <b>和 {@code vectorize.keyword-recall} / {@code elasticsearch.recall-enabled} 的关系</b>:
         * 那两个是「某一路要不要开」,这个是「关键词那两路整体要不要开」——
         * 本开关关掉时,那两路连查都不查(省掉一次 ES 查询和一次 SQL 查询)。
         */
        private boolean hybridEnabled = true;

        /**
         * RRF 的平滑常数 {@code k} —— 名次换算成得分时的分母偏移:{@code 1/(k + 名次)}。
         *
         * <p>⚠️ <b>60 是业界默认值</b>(Elasticsearch 内置 RRF 的 {@code rank_constant} 也是 60):
         * 名次靠后的贡献被压得很小,免得「排第一」这件事本身盖过「两路都命中」这件事。
         *
         * <p>⚠️ <b>调小的后果</b>(比如 10):第 1 名 1/11 = 0.0909,第 2 名 1/12 = 0.0833 ——
         * 名次之间的差距被放大,「谁排第一」几乎决定了胜负,「两路都命中」的加成显得不值一提。
         *
         * <p>⚠️ <b>调大的后果</b>(比如 600):第 1 名 1/601 = 0.00166,第 20 名 1/620 = 0.00161 ——
         * 差距几乎被抹平,「在几路里出现」比「名次高低」更重要了。
         *
         * <p>⚠️ <b>别照抄别处的数</b>:这个值跟着「每路捞多深」一起看才有意义。
         * 先用默认值跑一轮,再拿同一个问题对比几组(见 {@code rrf-k} 的日志)。
         */
        private int rrfK = 60;

        /**
         * 向量召回这一路捞多少条候选 —— 比最终给模型的条数多取一些。
         *
         * <p>⚠️ <b>这是「底线」,不是最终值</b>:实际捞的数量 = {@code max(这里的值, 要给的条数 × 4)}。
         * 「×4」是过取倍数 —— 后面还要按「文件还在不在」「距离够不够近」筛掉一批,
         * 不多取的话筛完可能不够填满 top-k。
         *
         * <p>⚠️ <b>调大它的意义</b>:捞得更深,同一个块才有机会<b>在两路里都出现</b> ——
         * 而 RRF 的加分正是靠「两路都出现」(见 {@code RrfFusion})。
         * 捞得不够深,融合就退化成「两堆结果拼在一起」,谁也不加分。
         */
        private int vectorTopK = 20;

        /**
         * PG 字面召回那一路捞多少条候选 —— 语义和 {@link #vectorTopK} 一个道理。
         *
         * <p>⚠️ 这一路只在问题里带「型号 / 错误码」这类精确词时才会查(见 {@code PreciseTermSupport}),
         * 普通问题不查 —— 所以这里的值调大,平时的开销一点不变。
         */
        private int keywordTopK = 20;

        /**
         * ES 全文召回那一路捞多少条候选 —— 语义和 {@link #vectorTopK} 一个道理。
         *
         * <p>⚠️ <b>它原来在 {@code elasticsearch.recall-size} 下面</b>:
         * 「这一路捞多深」和「ES 的门槛怎么调」是两件事,放在一起调容易顾此失彼,
         * 现在三路的深度凑到 {@code retrieval} 下一处,比例关系一眼看得见。
         */
        private int esTopK = 20;

        public boolean isHybridEnabled() {
            return hybridEnabled;
        }

        public void setHybridEnabled(boolean hybridEnabled) {
            this.hybridEnabled = hybridEnabled;
        }

        public int getRrfK() {
            return rrfK;
        }

        public void setRrfK(int rrfK) {
            this.rrfK = rrfK;
        }

        public int getVectorTopK() {
            return vectorTopK;
        }

        public void setVectorTopK(int vectorTopK) {
            this.vectorTopK = vectorTopK;
        }

        public int getKeywordTopK() {
            return keywordTopK;
        }

        public void setKeywordTopK(int keywordTopK) {
            this.keywordTopK = keywordTopK;
        }

        public int getEsTopK() {
            return esTopK;
        }

        public void setEsTopK(int esTopK) {
            this.esTopK = esTopK;
        }
    }

    /**
     * Rerank 重排序(Cross-Encoder 精排)—— 对应 {@code app.customer-service.rerank.*}。
     *
     * <p><b>它解决的是「召回到了,但排错了」</b>:向量 / 关键词召回只保证「这几条沾边」,
     * 至于「哪一条最能回答这个问题」,得让模型把<b>问题和候选正文放在一起看一遍</b>才判断得出来
     * —— 这就是 Cross-Encoder(交叉编码器):问题 + 文档一起进模型,出一个相关性分数。
     *
     * <p>⚠️ <b>向量那边是 Bi-Encoder(双编码器)</b>:问题、文档<b>分别</b>编码成向量,再算相似度。
     * 好处是文档向量能提前算好存起来,查询时只编码问题(快);
     * 坏处是「问题」和「文档」从<b>头到尾没见过面</b> —— 相似度只是「像不像」,不是「答不答得上」。
     * Rerank 正好补这一刀:召回之后,拿小范围候选做一次「联合判断」。
     *
     * <p>⚠️ <b>它是「锦上添花」,不是「必需品」</b>:重排接口挂了 / 余额不足 / 模型不可用,
     * 一律退回 RRF 融合顺序 —— 检索链路照常(见 {@code RerankServiceImpl})。
     */
    public static class Rerank {

        /**
         * 总开关 —— 关掉之后<b>检索链路一个字都不变</b>(还是 RRF 融合顺序 + 原来的 top-k)。
         *
         * <p>⚠️ <b>这是「优化前 / 优化后」的对照组开关</b>:改回 {@code false} 重启,
         * 就能拿同一个问题对比两个版本的回答 —— 才知道重排到底帮上了忙,
         * 还是只是「看起来更热闹」。
         */
        private boolean enabled = false;

        /** 重排模型名(百炼的文本排序模型) */
        private String model = "qwen3-rerank";

        /**
         * 百炼「文本排序」接口地址。
         *
         * <p>⚠️ <b>用业务空间(key 是 {@code sk-ws-} 开头)时要换成业务空间自己的域名</b>,
         * 否则网关直接拒收请求(报「Required body invalid」,看不出是地址不对)。
         */
        private String apiUrl = "https://dashscope.aliyuncs.com/api/v1/services/rerank/text-rerank/text-rerank";

        /**
         * API key —— <b>留空就借 {@code app.customer-service.embedding.api-key} 的那把</b>。
         *
         * <p>⚠️ <b>借用的方向只有这一个</b>:重排没配 key 就借向量的,
         * <b>反过来绝不成立</b> —— 配给重排的 key 不许拿去调向量模型
         * (两个模型的配额、计费、权限都是单独的)。
         */
        private String apiKey = "";

        /**
         * 重排后<b>最终喂给模型</b>的条数。
         *
         * <p>⚠️ <b>这是「提示词里放几条知识」的开关</b>:调小 = 上下文更干净、更省 token,
         * 但也可能漏掉「排第 4 的那条其实也答得上」的内容。
         *
         * <p>⚠️ <b>它同时是上限</b>:请求里显式指定 {@code topK}(比它大)也不作数 ——
         * 要更多就调大这个值。
         */
        private int topN = 3;

        /**
         * 送进重排的<b>候选条数</b> —— 也就是「重排这一轮要细看几块」。
         *
         * <p>⚠️ <b>这是「精排的深度」,直接决定重排这一次花多少 token</b>:
         * 厂商按输入的 token 数计费,候选越多、正文越长,花的钱越多。
         * 5 条 × 每条 250 字,实测一次 ≈ 700 token(本项目真库实测:6 条 × 300 字 ≈ 1034 token)。
         *
         * <p>⚠️ 别为了「多看几条」往上调:重排是<b>精排</b>,不是召回 ——
         * 真正该多捞的是召回那一层(见 {@code retrieval.*-top-k}),不是这里。
         */
        private int candidateLimit = 5;

        /**
         * 每条候选送进重排时,正文截断到多少个字符。
         *
         * <p>⚠️ <b>不截断的话,一次重排就能把厂商的输入上限顶穿</b>:
         * 本项目的块是 500 token 一块,几块加起来就超了厂商的单请求上限
         * ({@code qwen3-rerank} 单条最大输入 4000 token)—— 超了不是「截掉一点」,
         * 是<b>整次请求失败</b>,检索直接退回融合顺序。
         *
         * <p>⚠️ <b>截断会损失信息</b>:FAQ 这种「问句 + 答句」的结构,
         * 前几百字通常就是问题和解法,截掉的是后面的补充说明 —— 收益最大、损失最小的位置。
         */
        private int maxDocChars = 250;

        /** 调用超时(秒)—— 重排是「小模型 + 短输入」,正常 1~2 秒就回 */
        private int timeoutSeconds = 15;

        /**
         * 重排结果的缓存时长(秒)。
         *
         * <p>⚠️ <b>这个开关是省钱的</b>:重排按 token 计费,同一个问题反复问(前端重试、
         * 用户连着问同样的问题)时,答案可以直接复用,不用再调一次厂商接口。
         * 缓存键 = 问题 + 候选块 ID 列表,所以换了问题 / 换了候选都会重新算。
         */
        private int cacheTtlSeconds = 600;

        /** 缓存最多留多少条结果 */
        private int cacheMaxSize = 256;

        public boolean isEnabled() {
            return enabled;
        }

        public void setEnabled(boolean enabled) {
            this.enabled = enabled;
        }

        public String getModel() {
            return model;
        }

        public void setModel(String model) {
            this.model = model;
        }

        public String getApiUrl() {
            return apiUrl;
        }

        public void setApiUrl(String apiUrl) {
            this.apiUrl = apiUrl;
        }

        public String getApiKey() {
            return apiKey;
        }

        public void setApiKey(String apiKey) {
            this.apiKey = apiKey;
        }

        public int getTopN() {
            return topN;
        }

        public void setTopN(int topN) {
            this.topN = topN;
        }

        public int getCandidateLimit() {
            return candidateLimit;
        }

        public void setCandidateLimit(int candidateLimit) {
            this.candidateLimit = candidateLimit;
        }

        public int getMaxDocChars() {
            return maxDocChars;
        }

        public void setMaxDocChars(int maxDocChars) {
            this.maxDocChars = maxDocChars;
        }

        public int getTimeoutSeconds() {
            return timeoutSeconds;
        }

        public void setTimeoutSeconds(int timeoutSeconds) {
            this.timeoutSeconds = timeoutSeconds;
        }

        public int getCacheTtlSeconds() {
            return cacheTtlSeconds;
        }

        public void setCacheTtlSeconds(int cacheTtlSeconds) {
            this.cacheTtlSeconds = cacheTtlSeconds;
        }

        public int getCacheMaxSize() {
            return cacheMaxSize;
        }

        public void setCacheMaxSize(int cacheMaxSize) {
            this.cacheMaxSize = cacheMaxSize;
        }
    }

    /**
     * Elasticsearch(关键词召回那一路)的配置 —— 对应 {@code app.customer-service.elasticsearch.*}。
     *
     * <p>⚠️ <b>这一路是「加」上去的,不是「换」掉向量那一路的</b>:
     * 向量召回管语义(「怎么加入星球」),ES 管字面(「A3052」「退款政策是什么」),
     * 两路的结果最后用 RRF 融合(见 {@code RagService})。
     */
    public static class Elasticsearch {

        /**
         * 总开关 —— 关掉之后:<b>既不往 ES 写,也不从 ES 读</b>。
         *
         * <p>⚠️ <b>关掉它不会影响向量召回</b>:向量那一路是独立的(见 {@code RagService})。
         * 它的用处是「ES 服务暂时不可用 / 还没搭好」时,把这一路整体摘掉,
         * 检索退回纯向量 —— 而不是让每次检索都等 ES 超时。
         *
         * <p>⚠️ <b>ES 挂掉不会让应用起不来</b>:客户端是懒连接的,连不上也照样启动,
         * 只是检索时那一路拿不到结果(降级成「没有关键词命中」,见 {@code EsChunkServiceImpl})。
         */
        private boolean enabled = true;

        /**
         * 文档块索引名称 —— ES 里一个 chunk 一条文档,索引就是这些文档的集合。
         *
         * <p>⚠️ <b>别和别的用途混用同一个索引</b>:索引里存的是「切好的知识块」,
         * 混进别的东西(日志、原始文档)会让按 {@code file_id} 的清理删不干净。
         */
        private String indexName = "rag_chunk";

        /**
         * 一次 bulk 写多少条文档。
         *
         * <p>⚠️ <b>别设太大</b>:一次请求太大,服务端可能直接拒收
         * (默认 {@code http.max_content_length} 是 100MB),而且失败时整批重来的代价也大。
         * 500 条 × 500 token 的块 ≈ 1MB 出头,很安全。
         */
        private int bulkBatchSize = 500;

        /**
         * 检索时<b>要不要</b>用 ES 这一路。
         *
         * <p>⚠️ 和 {@link #enabled} 分开:「往 ES 写」和「从 ES 读」是两件事 ——
         * 有时候先把数据灌进去(方便用 Apipost 直接查、调分词),但检索暂时不走它。
         */
        private boolean recallEnabled = true;

        /**
         * ES 命中的<b>最低分</b>(BM25 分数)—— 低于它的命中直接丢掉。
         *
         * <p>⚠️ <b>为什么需要这个门槛</b>:向量召回有距离门槛(见 {@code maxDistance}),
         * ES 这边也得有 —— 不然「北京今天天气怎么样」这种问题,
         * 只要知识库里出现过「北京」两个字,ES 就会把那块捞上来喂给模型。
         * 模型拿它当依据编答案,那种带「据知识库」样子的胡话,比老实说「没查到」危险得多。
         *
         * <p>⚠️ <b>BM25 分数没有绝对值</b>:它跟着语料规模、文档长度、词频一起变,
         * 换语料就得重量一遍(别照抄别处的数)。默认 0 = 不设门槛。
         *
         * <p>⚠️ <b>实测(本项目 7 块的 FAQ 语料)说明固定门槛<b>分不开</b>相关和不相关</b>:
         * 相关的问句最低 1.06 分,无关的问句最高能到 1.87 分(靠「怎么」「什么」这种
         * 高频词蹭上的)—— 两条区间是<b>重叠</b>的。所以固定门槛只能挡掉「明显不相关」的,
         * 真正的精度得靠 {@link #scoreRatio} 这个相对门槛 + 向量那一路的距离门槛。
         */
        private double minScore = 0.0D;

        /**
         * ES 命中的<b>相对门槛</b> —— 分数不到「这次最好的那条」的这个比例就丢掉。
         *
         * <p>⚠️ <b>为什么要有它</b>(和向量那边的 {@code distanceMargin} 一个道理):
         * 一次检索里的命中分数是「有层次的」—— 问「加入星球都能享受哪些服务」时,
         * 服务清单那条 2.5 分、加入方式那条 1.8 分,而退款政策那条只有 0.05 分
         * (靠「服务」两个字蹭上的)。那个 0.05 分的块进了提示词,
         * 模型可能拿它当依据编答案 —— 而它和用户的问题其实没关系。
         *
         * <p>⚠️ <b>拿「最好的那条」当尺子,门槛跟着语料自己适应</b>:
         * BM25 的绝对分数换一批语料就全变了(实测:相关的最低 1.06,
         * 无关的最高 1.87,固定门槛根本分不开),但「这次最好的那条是它的几分之几」
         * 这个比例是稳的。
         *
         * <p>取值 0.3 = 只要达到最高分的 30% 就留下。调大更严(噪声更少、召回更少),
         * 调小更松。设成 0 = 不设相对门槛。
         */
        private double scoreRatio = 0.3D;

        public boolean isEnabled() {
            return enabled;
        }

        public void setEnabled(boolean enabled) {
            this.enabled = enabled;
        }

        public String getIndexName() {
            return indexName;
        }

        public void setIndexName(String indexName) {
            this.indexName = indexName;
        }

        public int getBulkBatchSize() {
            return bulkBatchSize;
        }

        public void setBulkBatchSize(int bulkBatchSize) {
            this.bulkBatchSize = bulkBatchSize;
        }

        public boolean isRecallEnabled() {
            return recallEnabled;
        }

        public void setRecallEnabled(boolean recallEnabled) {
            this.recallEnabled = recallEnabled;
        }

        public double getMinScore() {
            return minScore;
        }

        public void setMinScore(double minScore) {
            this.minScore = minScore;
        }

        public double getScoreRatio() {
            return scoreRatio;
        }

        public void setScoreRatio(double scoreRatio) {
            this.scoreRatio = scoreRatio;
        }
    }
}
