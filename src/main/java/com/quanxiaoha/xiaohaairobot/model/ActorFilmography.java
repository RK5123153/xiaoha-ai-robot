package com.quanxiaoha.xiaohaairobot.model;

import com.fasterxml.jackson.annotation.JsonPropertyOrder;

import java.util.List;

/**
 * 演员 - 代表作电影集合(结构化输出的目标类型)。
 *
 * <p>用 record 而不是普通类:两个字段、不可变、equals/hashCode 天生就有,
 * 而且 Jackson 能直接把它序列化成 JSON —— 结构化输出转换器
 * ({@code BeanOutputConverter})就是按这个类生成 JSON Schema 的:
 *
 * <pre>
 * {
 *   "type": "object",
 *   "properties": {
 *     "actor":  { "type": "string" },
 *     "movies": { "type": "array", "items": { "type": "string" } }
 *   },
 *   "required": ["actor", "movies"]
 * }
 * </pre>
 *
 * @param actor  演员名
 * @param movies 代表作电影名列表
 */
@JsonPropertyOrder({"actor", "movies"})
public record ActorFilmography(String actor, List<String> movies) {
}
