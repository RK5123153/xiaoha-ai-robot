package com.quanxiaoha.xiaohaairobot.model;

import lombok.AllArgsConstructor;
import lombok.Data;
import lombok.NoArgsConstructor;

import java.util.List;

/**
 * 书籍信息(结构化输出的目标类型)。
 *
 * <p>这里刻意用<b>普通 bean</b>(Lombok {@code @Data})而不是 record ——
 * 业务里绝大多数表实体都是这种写法,得让结构化输出对普通 bean 也能用。
 *
 * <p>两个注解不能省:
 * <ul>
 *   <li>{@code @NoArgsConstructor}:Jackson 反序列化需要无参构造器</li>
 *   <li>getter/setter({@code @Data} 生成):JSON Schema 生成器靠 getter 推导字段,
 *       没有 getter 的话 schema 会是空的,模型就不知道该输出什么</li>
 * </ul>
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
