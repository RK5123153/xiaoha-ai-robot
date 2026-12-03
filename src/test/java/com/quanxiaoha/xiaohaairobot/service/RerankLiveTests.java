package com.quanxiaoha.xiaohaairobot.service;

import com.quanxiaoha.xiaohaairobot.config.CustomerServiceProperties;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;
import org.springframework.ai.document.Document;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Rerank 的<b>真接口</b>冒烟测试 —— <b>默认不跑</b>(要显式打开)。
 *
 * <p>⚠️ <b>它烧 token</b>:厂商按输入的 token 计费,所以它跟其它单测不一样 ——
 * 别的单测用本地假接口(见 {@link RerankServiceTests}),这个是真刀真枪调一次。
 * 平时跑构建时它应该是「跳过」的状态。
 *
 * <p><b>打开方式</b>(key 从系统属性传进来,别写进代码):
 * <pre>
 *   mvn test -Dtest=RerankLiveTests -Drerank.live=true -Drerank.key=xxx
 * </pre>
 *
 * <p>⚠️ <b>这一趟主要验三件事</b>(单元测试用假接口验不了):
 * <ol>
 *   <li>百炼的请求格式确实是我们发的那一套(模型名 / input 结构);</li>
 *   <li><b>请求体里的中文转义之后,厂商照样认得</b>(网关放行 + 模型能理解);</li>
 *   <li>分数是真的能把「最相关的那块」排到最前面。</li>
 * </ol>
 */
class RerankLiveTests {

    @Test
    @EnabledIfSystemProperty(named = "rerank.live", matches = "true")
    @DisplayName("真接口:重排能把最相关的那块排到最前面")
    void liveRerank() {
        String key = System.getProperty("rerank.key");
        CustomerServiceProperties properties = new CustomerServiceProperties();
        properties.getRerank().setEnabled(true);
        properties.getRerank().setApiKey(key);
        properties.getRerank().setCandidateLimit(6);
        properties.getRerank().setMaxDocChars(300);

        RerankServiceImpl service = new RerankServiceImpl(properties);

        // 三块候选:服务清单 / 退款政策 / 技术栈 —— 问的是「能享受哪些服务」
        List<Document> candidates = List.of(
                Document.builder().id("d1")
                        .text("星球是博主「犬小哈」运营的 Java 项目实战社群,主打陪伴式学习,"
                                + "加入即可享受专属项目实战专栏、1v1 简历优化、专属答疑等服务。").build(),
                Document.builder().id("d2")
                        .text("退款政策:购买后 7 天内可以无理由全额退款,先慢慢看内容、确认适合再决定。").build(),
                Document.builder().id("d3")
                        .text("技术栈:Spring Boot 3 + MyBatis Plus + Vue3 + Vite 4 + Ant Design Vue + Tailwind CSS。").build());

        List<Document> result = service.rerank("加入星球都能享受哪些服务呀?", candidates);

        assertEquals(3, result.size(), "三块候选都该还在(重排不丢块)");
        assertEquals("d1", result.get(0).getId(),
                "「服务清单」那块最相关,应该排第一(实际第一块是 " + result.get(0).getId() + ")");
        Object score = result.get(0).getMetadata().get(RerankServiceImpl.SCORE_METADATA_KEY);
        assertTrue(score instanceof Number, "第一块该带上重排得分");
        System.out.println("[rerank-live] 第一块得分 = " + score);
    }
}
