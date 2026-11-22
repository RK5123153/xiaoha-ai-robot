package com.quanxiaoha.xiaohaairobot.config;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.stereotype.Component;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * 提示词模板的附属配置(目前只有「变量别名」)—— 对应 {@code app.prompt-templates.*}。
 *
 * <p>规则:同名参数优先 —— 调用方同时传了 {@code description} 和 {@code message} 时,以 {@code description} 为准。
 */
@Component
@ConfigurationProperties(prefix = "app.prompt-templates")
public class PromptTemplateProperties {

    /**
     * 变量别名表:模板名 → (模板变量名 → 可替代的参数名)。
     *
     * <p>key 是模板名(文件名去掉扩展名),value 是「变量名 → 别名参数名」的映射。
     * key 用 {@value #GLOBAL_ALIAS_KEY} 表示对所有模板生效的公共别名。
     */
    private Map<String, Map<String, String>> aliases = new LinkedHashMap<>();

    /** 公共别名的 key(对所有模板生效) */
    public static final String GLOBAL_ALIAS_KEY = "default";

    public Map<String, Map<String, String>> getAliases() {
        return aliases;
    }

    public void setAliases(Map<String, Map<String, String>> aliases) {
        this.aliases = aliases;
    }

    /**
     * 取某个模板的别名表(公共别名 + 该模板自己的别名,后者覆盖前者)。
     *
     * @param templateName 模板名
     * @return 「模板变量名 → 别名参数名」的映射;没有就是空表
     */
    public Map<String, String> aliasesOf(String templateName) {
        Map<String, String> merged = new LinkedHashMap<>(aliases.getOrDefault(GLOBAL_ALIAS_KEY, Map.of()));
        merged.putAll(aliases.getOrDefault(templateName, Map.of()));
        return merged;
    }
}
