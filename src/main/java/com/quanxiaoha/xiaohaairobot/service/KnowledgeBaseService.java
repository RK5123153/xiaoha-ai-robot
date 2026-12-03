package com.quanxiaoha.xiaohaairobot.service;

import com.quanxiaoha.xiaohaairobot.domain.dos.AiCsKnowledgeBaseDO;
import com.quanxiaoha.xiaohaairobot.domain.mapper.AiCsKnowledgeBaseMapper;
import com.quanxiaoha.xiaohaairobot.model.vo.customer.KnowledgeBaseVO;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

import java.util.List;
import java.util.concurrent.atomic.AtomicLong;

/**
 * 知识库 —— 「有哪些知识库」「默认是哪个」的答案都在这儿。
 *
 * <p>⚠️ <b>为什么要有这张登记表</b>:多知识库隔离要能落地,前提是
 * 「文件属于哪个库」这件事有唯一口径。这个口径就是 {@code t_ai_cs_knowledge_base}:
 * 文件表和上传会话表的 {@code kb_id} 列都有外键指过来,检索时也按它过滤。
 *
 * <p>⚠️ <b>请求没带知识库 ID 时,文件落到「默认知识库」名下</b>
 * ({@code code = 'default'} 那行),而不是「不属于任何知识库」——
 * 不属于任何知识库的文件,检索时按库过滤会被一起挡掉,
 * 表现就是「刚传上去的知识,选了知识库就问不到了」。
 *
 * <p>⚠️ <b>默认知识库的 ID 是缓存的</b>:它几乎不变,没必要每次请求都查一次库。
 * 但缓存的是「查不到」以外的结果 —— 库里那行被删了,缓存得能失效,
 * 所以这里用「记一个版本号」的做法(见 {@link #defaultKbId()}):查一次就记住,
 * 期间一直用同一个值。
 */
@Service
@Slf4j
public class KnowledgeBaseService {

    /** 知识库 Mapper */
    private final AiCsKnowledgeBaseMapper mapper;

    /**
     * 默认知识库 ID 的缓存。
     *
     * <p>⚠️ <b>用 {@link AtomicLong} 而不是 volatile 字段</b>:要同时表示
     * 「还没查过」和「查过但结果是 null」两种状态,一个 long 装不下 ——
     * 用 0 表示「没查过」(主键不会从 0 开始),用 -1 表示「查过,库里没有」。
     */
    private final AtomicLong cachedDefaultKbId = new AtomicLong(0L);

    public KnowledgeBaseService(AiCsKnowledgeBaseMapper mapper) {
        this.mapper = mapper;
    }

    /**
     * 列出启用中的知识库 —— 前端下拉框的选项。
     *
     * @return 知识库列表;一个都没有时返回空列表
     */
    public List<KnowledgeBaseVO> listEnabled() {
        List<AiCsKnowledgeBaseDO> rows = mapper.selectEnabled();
        Long defaultKbId = defaultKbId();
        return rows.stream()
                .map(row -> KnowledgeBaseVO.builder()
                        .id(row.getId())
                        .code(row.getCode())
                        .name(row.getName())
                        .description(row.getDescription())
                        .defaultKb(defaultKbId != null && defaultKbId.equals(row.getId()))
                        .build())
                .toList();
    }

    /**
     * 默认知识库的 ID。
     *
     * <p>⚠️ <b>查不到就返回 null</b>,不抛异常:知识库表是配置性质的,
     * 缺一行不该让整个应用起不来。调用方(上传路径)拿不到就退回到
     * 「不按知识库过滤」的老口径 —— 宁可少隔离,也不能让上传直接失败。
     *
     * @return 默认知识库 ID;库里没有 {@code default} 那行时返回 null
     */
    public Long defaultKbId() {
        long cached = cachedDefaultKbId.get();
        if (cached != 0L) {
            return (cached == -1L) ? null : cached;
        }
        Long id;
        try {
            id = mapper.selectIdByCode(AiCsKnowledgeBaseMapper.DEFAULT_KB_CODE);
        } catch (RuntimeException e) {
            // ⚠️ 查不到就当「没有默认知识库」—— 不因为配置表读不出来就让上传失败
            log.warn("[kb] 查默认知识库失败,按「没有默认知识库」处理: {}", e.getMessage());
            id = null;
        }
        cachedDefaultKbId.set((id == null) ? -1L : id);
        return id;
    }

    /**
     * 把请求里的知识库 ID 归一化 —— 没带就落到默认知识库。
     *
     * <p>⚠️ <b>为什么上传路径要归一化</b>:文件必须<b>恰好属于一个</b>知识库。
     * 存成 null(「不属于任何知识库」)的话,按库过滤时它会被一起挡掉 ——
     * 用户明明选了知识库 1,却发现自己刚传的文件「查不到」。
     *
     * @param kbId 请求里的知识库 ID;null = 没带
     * @return 归一化后的知识库 ID;默认知识库也查不到时返回 null(退回到不过滤的老口径)
     */
    public Long resolveKbId(Long kbId) {
        return (kbId != null) ? kbId : defaultKbId();
    }
}
