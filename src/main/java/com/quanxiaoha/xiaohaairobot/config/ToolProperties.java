package com.quanxiaoha.xiaohaairobot.config;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.List;

/**
 * 工具调用(Tool Calling)的默认配置 —— 对应 {@code app.tools.*}。
 *
 * <p><b>为什么要「默认开启」</b>:模型的知识有截止日期,它<b>不知道「现在」是哪天</b>。
 * 不给工具的话,用户问「今天是几号」只能得到一句「我无法读取实时日期」——
 * 这正是聊天界面里最常见的无厘头回答。
 *
 * <p>所以把「取当前时间」这种零成本、几乎不会误触发的工具设为默认开启:
 * 每次请求多带几百 token,换来「今天几号」「现在几点」这类问题能直接答对。
 *
 * <p>调用方仍然可以用 {@code ?tools=} 覆盖:{@code ?tools=weather} 只开天气,
 * {@code ?tools=none} 一个都不开(见 {@link com.quanxiaoha.xiaohaairobot.tools.ToolRegistry})。
 */
@Component
@ConfigurationProperties(prefix = "app.tools")
public class ToolProperties {

    /**
     * 请求<b>没带</b> {@code ?tools=} 时默认开启哪些工具(短名,见 {@code GET /v2/ai/tools})。
     *
     * <p>默认只开 {@code datetime}(取当前日期时间):零成本、不调任何外部服务。
     * {@code weather} 会真的发 HTTP 请求查天气,要不要默认开由使用者决定 ——
     * 想开就在这里加一行(或者让前端传 {@code ?tools=weather})。
     *
     * <p>置成空列表 = 默认一个工具都不开(回到「纯聊天」)。
     */
    private List<String> defaultTools = new ArrayList<>(List.of("datetime"));

    public List<String> getDefaultTools() {
        return defaultTools;
    }

    public void setDefaultTools(List<String> defaultTools) {
        this.defaultTools = defaultTools;
    }
}
