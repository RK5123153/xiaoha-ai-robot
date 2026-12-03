package com.quanxiaoha.xiaohaairobot.support;

import org.springframework.ai.document.Document;
import org.springframework.ai.document.DocumentMetadata;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * RRF(Reciprocal Rank Fusion,倒数排名融合)—— 把<b>多路</b>召回的结果合成一路。
 *
 * <p><b>公式</b>:
 * <pre>
 *   score(d) = Σ  1 / (k + rank_i(d))
 * </pre>
 * <ul>
 *   <li>{@code rank_i(d)}:块 d 在第 i 路里的名次,<b>从 1 开始</b>(第 1 名贡献 1/(k+1));</li>
 *   <li>{@code k}:平滑常数(默认 {@link #DEFAULT_K})。调大 → 名次之间的差距被抹平,
 *       「两路都认它」这件事就更值钱;调小 → 头名的优势被放大;</li>
 *   <li>Σ:各路的贡献相加 —— <b>同一个块在几路里出现,就得分几次</b>,
 *       这正是「两路都认它」的块会排到前面的原因。</li>
 * </ul>
 *
 * <p><b>为什么只看名次、不看分数</b>:各路的分数根本不可比 ——
 * 向量那边是余弦距离(越小越像),PG 字面那边是「命中了几个词」,ES 那边是 BM25 分数。
 * 三种分数的范围和方向都不一样,直接相加排序等于给某一路偷偷加权了。
 * 名次是统一的度量:第 1 名就是第 1 名。
 *
 * <p><b>为什么「同一个块」按文档 ID 判定</b>:向量库、PG、ES 里存的是<b>同一批块</b>,
 * 三边用同一个 ID(见 {@code MdVectorizeService#deterministicId})——
 * ID 对不上,融合就退化成「把两堆结果拼在一起」,去重和叠加全失效。
 *
 * <p><b>排序是全序</b>(融合分降序 → 距离升序 → 块 ID 升序):
 * 只按融合分排的话,同分的块之间谁在前面取决于遍历顺序 ——
 * 同一个问题两次检索给出的顺序可能不一样,没法拿来做效果对比。
 * 补上后两条兜底规则,结果才是可复现的。
 *
 * <p>⚠️ <b>同分时为什么用「距离小的排前面」</b>:向量那一路的块带着距离元数据,
 * 关键词那两路没有(按无穷大算)。所以「向量 + 关键词都命中」的块,
 * 会比「只有 ES 认」的块排得靠前 —— 这符合直觉:向量认它,说明语义上就沾边。
 */
public final class RrfFusion {

    /**
     * RRF 的默认平滑常数。
     *
     * <p>60 是业界默认值(Elasticsearch 内置 RRF 的 {@code rank_constant} 也是 60):
     * 名次靠后的贡献被压得很小,免得「排第一」这件事本身盖过「两路都命中」这件事。
     */
    public static final int DEFAULT_K = 60;

    private RrfFusion() {
    }

    /**
     * 多路召回结果融合。
     *
     * @param routes 各路的召回结果。<b>key 是路的名字</b>(日志里显示用,比如 {@code V}/{@code K}/{@code E}),
     *                 <b>value 是按名次从前往后排好的块</b>;Map 的<b>遍历顺序 = 路的优先级</b>
     *                 (同一个块多路命中时,靠前的路那份文档留作底稿)
     * @param k      平滑常数;{@code <= 0} 按 {@link #DEFAULT_K} 之外的值处理(见实现里的夹取)
     * @return 融合结果
     */
    public static Result fuse(Map<String, List<Document>> routes, int k) {
        if (routes == null || routes.isEmpty()) {
            return Result.empty();
        }
        // ⚠️ k 夹到 >= 0:名次从 1 开始,k = -1 时第 1 名的分母是 0 → 除零得到 Infinity,
        //    那会让「排第一」变成无穷大、彻底乱掉。配错了就当 0(名次差距最大)处理。
        int constant = Math.max(k, 0);

        // 块 ID → 融合得分
        Map<String, Double> scores = new LinkedHashMap<>();
        // 块 ID → 文档(同一个块只留一份;多路命中时把各路的元数据合到一起)
        Map<String, Document> documents = new LinkedHashMap<>();
        // 块 ID → 来源(给日志看):"V8+E1" = 向量路第 8 名 + ES 路第 1 名
        Map<String, String> sources = new LinkedHashMap<>();

        for (Map.Entry<String, List<Document>> route : routes.entrySet()) {
            List<Document> hits = route.getValue();
            if (hits == null || hits.isEmpty()) {
                continue;
            }
            String name = route.getKey();
            for (int i = 0; i < hits.size(); i++) {
                Document document = hits.get(i);
                if (document == null || document.getId() == null) {
                    continue;
                }
                String id = document.getId();
                // ⚠️ 名次从 1 开始:第 1 名贡献 1/(k+1),不是 1/k
                int rank = i + 1;
                scores.merge(id, 1.0D / (constant + rank), Double::sum);
                sources.merge(id, name + rank, (a, b) -> a + "+" + b);
                // ⚠️ merge 的第三个参数**只在 key 已存在时**才被调用:
                //    第一次出现的块原样留下,后面几路命中时才把元数据合进来。
                documents.merge(id, document, RrfFusion::mergeMetadata);
            }
        }

        if (documents.isEmpty()) {
            return Result.empty();
        }

        List<Document> fused = documents.entrySet().stream()
                .sorted((a, b) -> {
                    // 1) 融合分高的在前
                    int byScore = Double.compare(scores.get(b.getKey()), scores.get(a.getKey()));
                    if (byScore != 0) {
                        return byScore;
                    }
                    // 2) 同分:距离小的在前(关键词那两路的块没有距离,按无穷大算)
                    int byDistance = Double.compare(distanceOrInfinity(a.getValue()),
                            distanceOrInfinity(b.getValue()));
                    if (byDistance != 0) {
                        return byDistance;
                    }
                    // 3) 还同分:按块 ID 排 —— 保证结果可复现(不依赖遍历顺序)
                    return a.getKey().compareTo(b.getKey());
                })
                .map(Map.Entry::getValue)
                .toList();

        return new Result(fused, Map.copyOf(scores), Map.copyOf(sources));
    }

    /**
     * 同一个块被多路命中时,把后面几路的元数据补进前面那一份。
     *
     * <p>⚠️ <b>已有的键不覆盖</b>:向量那一路带着 {@code distance},
     * ES 那一路带着 {@code esScore} —— 两边都要留(排查「这条为什么被捞上来」时两个分数都得看)。
     * 但同一个键(比如 {@code mdStorageId})以<b>靠前那路</b>的为准,免得被后路的空值覆盖掉。
     *
     * @param primary 靠前那路的文档(底稿)
     * @param extra   后面那路的文档(只补它有、主稿没有的键)
     * @return 合并后的文档;没需要补的键时原样返回主稿
     */
    private static Document mergeMetadata(Document primary, Document extra) {
        Map<String, Object> metadata = new LinkedHashMap<>(primary.getMetadata());
        boolean changed = false;
        for (Map.Entry<String, Object> entry : extra.getMetadata().entrySet()) {
            // ⚠️ Spring AI 的 Document 不接受 null 的元数据值(建对象时直接抛异常)—— 没有就不放
            if (entry.getValue() == null || metadata.containsKey(entry.getKey())) {
                continue;
            }
            metadata.put(entry.getKey(), entry.getValue());
            changed = true;
        }
        if (!changed) {
            return primary;
        }
        // ⚠️ 用 mutate() 复制一份再改:别就地改主稿的元数据 ——
        //    主稿是召回那一路返回的对象,就地改了会把它一起带偏。
        return primary.mutate().metadata(metadata).build();
    }

    /**
     * 块的距离(越小越像)。
     *
     * @param document 块
     * @return 距离;没有距离元数据(或不是数字)返回 {@code null}
     */
    public static Double distanceOf(Document document) {
        if (document == null) {
            return null;
        }
        Object distance = document.getMetadata().get(DocumentMetadata.DISTANCE.value());
        if (distance instanceof Number number) {
            return number.doubleValue();
        }
        if (distance == null) {
            return null;
        }
        try {
            return Double.parseDouble(String.valueOf(distance));
        } catch (NumberFormatException e) {
            return null;
        }
    }

    /**
     * 块的距离;没有的按<b>无穷大</b>算(排序时沉到最后,门槛那一关直接把它滤掉)。
     *
     * @param document 块
     * @return 距离
     */
    public static double distanceOrInfinity(Document document) {
        Double distance = distanceOf(document);
        return (distance == null) ? Double.POSITIVE_INFINITY : distance;
    }

    /**
     * 融合结果。
     *
     * @param documents 排好序的块(最相关的在前)
     * @param scores    块 ID → 融合得分
     * @param sources   块 ID → 来源(各路的名次,例:{@code "V8+E1"})
     */
    public record Result(List<Document> documents, Map<String, Double> scores, Map<String, String> sources) {

        /** 空结果 */
        static Result empty() {
            return new Result(List.of(), Map.of(), Map.of());
        }

        /**
         * 某个块的来源描述(例:{@code "V8+E1"});没有就是空串。
         *
         * @param id 块 ID
         * @return 来源描述
         */
        public String sourceOf(String id) {
            return sources.getOrDefault(id, "");
        }

        /**
         * 某个块的融合得分;没有就是 0。
         *
         * @param id 块 ID
         * @return 融合得分
         */
        public double scoreOf(String id) {
            return scores.getOrDefault(id, 0.0D);
        }
    }
}
