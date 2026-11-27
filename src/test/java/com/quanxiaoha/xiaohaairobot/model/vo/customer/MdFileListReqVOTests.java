package com.quanxiaoha.xiaohaairobot.model.vo.customer;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.http.converter.json.Jackson2ObjectMapperBuilder;

import java.time.LocalDate;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

/**
 * {@link MdFileListReqVO} 的反序列化测试 —— 钉住「前端发的那份查询条件能原样收下」。
 *
 * <p>前端在条件查询里发的是:{@code fileName}(模糊)+ {@code startDate}/{@code endDate}
 * (yyyy-MM-dd 的**日期**,不是时间点)。日期这一层最容易翻车 ——
 * LocalDate 认不了 "2026-11-28T00:00:00" 这种带时间的串(会抛 400),
 * 所以这里直接把前端发的那种串钉住。
 */
class MdFileListReqVOTests {

    /**
     * 用 Spring Boot 实际那套 ObjectMapper(注册了 JavaTimeModule)。
     *
     * <p>⚠️ 别用裸的 {@code new ObjectMapper()}:它不认 java.time,
     *    LocalDate 会直接抛 "Java 8 date/time type not supported by default" ——
     *    那种失败跟真实环境不符,验的就不是线上会踩的坑了。
     */
    private static final ObjectMapper MAPPER = Jackson2ObjectMapperBuilder.json().build();

    @Test
    @DisplayName("前端的查询条件(文件名 + 起止日期)能被原样收下")
    void queryConditionsAreAccepted() throws Exception {
        MdFileListReqVO vo = MAPPER.readValue(
                "{\"current\":1,\"size\":10,\"fileName\":\"退换货\","
                        + "\"startDate\":\"2026-11-01\",\"endDate\":\"2026-11-28\"}",
                MdFileListReqVO.class);
        assertEquals("退换货", vo.getFileName());
        // ⚠️ 日期就是日期 —— 不能有时区偏移(偏移一天,「含当天」的语义就全错了)
        assertEquals(LocalDate.of(2026, 11, 1), vo.getStartDate());
        assertEquals(LocalDate.of(2026, 11, 28), vo.getEndDate());
        assertEquals(1, vo.getCurrent());
        assertEquals(10, vo.getSize());
    }

    @Test
    @DisplayName("不带条件的请求 → 三个条件都是 null(后端按「不过滤」处理)")
    void emptyQueryHasNoConditions() throws Exception {
        MdFileListReqVO vo = MAPPER.readValue("{\"current\":1,\"size\":10}", MdFileListReqVO.class);
        assertNull(vo.getFileName());
        assertNull(vo.getStartDate());
        assertNull(vo.getEndDate());
    }

    @Test
    @DisplayName("只带状态筛选(老的用法)照样收")
    void statusOnlyIsAccepted() throws Exception {
        MdFileListReqVO vo = MAPPER.readValue(
                "{\"current\":1,\"size\":10,\"status\":3}", MdFileListReqVO.class);
        assertEquals(3, vo.getStatus());
        assertNull(vo.getFileName());
    }
}
