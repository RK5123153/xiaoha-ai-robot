package com.quanxiaoha.xiaohaairobot.model;

import com.fasterxml.jackson.annotation.JsonPropertyOrder;

import java.util.List;

/**
 * 演员 - 代表作电影集合(结构化输出的目标类型)。
 *
 * <p>{@code BeanOutputConverter} 按这个类生成 JSON Schema,Jackson 能直接序列化 record。
 */
@JsonPropertyOrder({"actor", "movies"})
public record ActorFilmography(String actor, List<String> movies) {
}
