package com.quanxiaoha.xiaohaairobot.model;

import lombok.AllArgsConstructor;
import lombok.Data;
import lombok.NoArgsConstructor;

import java.util.List;

/**
 * 书籍信息(结构化输出的目标类型)。
 *
 * <p>刻意用<b>普通 bean</b>(Lombok {@code @Data})而不是 record,让结构化输出对普通 bean 也能用。⚠️ 两个注解不能省:{@code @NoArgsConstructor}(Jackson 反序列化需要无参构造器)和 getter({@code @Data} 生成,JSON Schema 生成器靠它推导字段,没有 getter schema 会是空的)。
 */
@Data
@AllArgsConstructor
@NoArgsConstructor
public class Book {

    /** 书名 */
    private String title;

    /** 作者 */
    private String author;

    /** 出版年份 */
    private Integer publishYear;

    /** 类型 */
    private List<String> genres;

    /** 简介 */
    private String description;
}
