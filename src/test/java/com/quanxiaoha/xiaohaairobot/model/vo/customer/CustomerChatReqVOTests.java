package com.quanxiaoha.xiaohaairobot.model.vo.customer;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * {@link CustomerChatReqVO} 的反序列化测试 —— 钉住「教程的字段名也能收」。
 *
 * <p>教程那版的入参字段叫 {@code message},本项目叫 {@code question};
 * 两个名字映射到同一个字段,前端照着哪边接都能用。
 */
class CustomerChatReqVOTests {

    private static final ObjectMapper MAPPER = new ObjectMapper();

    @Test
    @DisplayName("传 message(教程的字段名)→ 落到 question 上")
    void messageAliasIsAccepted() throws Exception {
        CustomerChatReqVO vo = MAPPER.readValue("{\"message\":\"退款政策是什么\"}", CustomerChatReqVO.class);
        assertEquals("退款政策是什么", vo.getQuestion());
    }

    @Test
    @DisplayName("传 question(本项目的字段名)→ 原样落上去")
    void questionIsAccepted() throws Exception {
        CustomerChatReqVO vo = MAPPER.readValue("{\"question\":\"退款政策是什么\"}", CustomerChatReqVO.class);
        assertEquals("退款政策是什么", vo.getQuestion());
    }

    @Test
    @DisplayName("教程的其它字段也认(chatId 原样带过来)")
    void chatIdIsAccepted() throws Exception {
        CustomerChatReqVO vo = MAPPER.readValue(
                "{\"message\":\"退款政策\",\"chatId\":\"1c17f7cb-9c9c-4c00-a4b5-0877c1ffef75\"}", CustomerChatReqVO.class);
        assertEquals("1c17f7cb-9c9c-4c00-a4b5-0877c1ffef75", vo.getChatId());
    }
}
