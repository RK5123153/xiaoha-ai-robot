package com.quanxiaoha.xiaohaairobot.model.vo.customer;

import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.validation.Validation;
import jakarta.validation.Validator;
import jakarta.validation.ValidatorFactory;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.http.converter.json.Jackson2ObjectMapperBuilder;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * {@link CheckFileReqVO} 的反序列化 + 校验测试 —— 钉住「文件检查」接口的入参。
 *
 * <p>MD5 这一列最容易翻车:数据库里是 {@code varchar(32)},前端要是传了个 64 位的长串
 * (或者干脆传了个空串),不校验的话就是一句看不懂的数据库错误(一个坏请求变成 500)。
 * 所以这里把格式校验钉死。
 */
class CheckFileReqVOTests {

    /**
     * 用 Spring Boot 实际那套 ObjectMapper。
     *
     * <p>⚠️ 别用裸的 {@code new ObjectMapper()}:它不认 java.time,
     *    验的就不是线上会踩的坑了。
     */
    private static final ObjectMapper MAPPER = Jackson2ObjectMapperBuilder.json().build();

    private static final ValidatorFactory VALIDATOR_FACTORY = Validation.buildDefaultValidatorFactory();

    private static final Validator VALIDATOR = VALIDATOR_FACTORY.getValidator();

    @AfterAll
    static void tearDown() {
        VALIDATOR_FACTORY.close();
    }

    @Test
    @DisplayName("前端发的那份入参能原样收下")
    void requestIsAccepted() throws Exception {
        CheckFileReqVO vo = MAPPER.readValue(
                "{\"fileMd5\":\"d41d8cd98f00b204e9800998ecf8427e\",\"kbId\":1}",
                CheckFileReqVO.class);
        assertEquals("d41d8cd98f00b204e9800998ecf8427e", vo.getFileMd5());
        assertEquals(1L, vo.getKbId());
        assertTrue(VALIDATOR.validate(vo).isEmpty(), "合法的入参不该有校验错误");
    }

    @Test
    @DisplayName("不带知识库 → kbId 是 null(默认知识库)")
    void kbIdIsOptional() throws Exception {
        CheckFileReqVO vo = MAPPER.readValue(
                "{\"fileMd5\":\"d41d8cd98f00b204e9800998ecf8427e\"}", CheckFileReqVO.class);
        assertNull(vo.getKbId());
        assertTrue(VALIDATOR.validate(vo).isEmpty());
    }

    @Test
    @DisplayName("MD5 为空 → 校验不通过")
    void blankMd5Rejected() {
        CheckFileReqVO vo = new CheckFileReqVO();
        vo.setFileMd5("   ");
        assertFalse(VALIDATOR.validate(vo).isEmpty(), "空 MD5 该被挡住");
    }

    @Test
    @DisplayName("MD5 格式不对(不是 32 位十六进制)→ 校验不通过")
    void malformedMd5Rejected() {
        CheckFileReqVO vo = new CheckFileReqVO();
        vo.setFileMd5("不是MD5");
        assertFalse(VALIDATOR.validate(vo).isEmpty(), "格式不对的 MD5 该被挡住");
    }

    @Test
    @DisplayName("MD5 位数不对(64 位)→ 校验不通过")
    void wrongLengthMd5Rejected() {
        CheckFileReqVO vo = new CheckFileReqVO();
        // SHA-256 是 64 位 —— 前端要是把 SHA-256 当 MD5 传上来,这里得挡住
        vo.setFileMd5("e3b0c44298fc1c149afbf4c8996fb92427ae41e4649b934ca495991b7852b855");
        assertFalse(VALIDATOR.validate(vo).isEmpty(), "64 位的摘要不是 MD5,该被挡住");
    }
}
