package com.quanxiaoha.xiaohaairobot.support;

import com.quanxiaoha.xiaohaairobot.config.ModelCatalogProperties.WebSearchConfig;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.prompt.ChatOptions;

import java.util.List;

/**
 * 一个协议的「联网搜索」能力 —— 怎么打开(请求侧)、怎么读回来源(响应侧)。
 *
 * <p><b>为什么按协议拆成策略</b>:不同厂商的联网搜索是两套完全不同的机制
 * (OpenAI 兼容协议往请求体里塞开关、Anthropic 协议挂服务端工具),
 * 而「来源」又藏在各自的响应结构里。全部塞进一个方法就只能写 if/else 分支,
 * 加一个新协议要动老代码;拆成策略就是加一个类,老的分支一个都不碰。
 *
 * <p>⚠️ 请求侧和响应侧必须配套:开了搜索就得能从同一个协议的响应里把来源读回来,
 * 否则「搜了但没有来源」,用户没法核对答案(这正是联网搜索最该给的东西)。
 */
public interface WebSearchProtocol {

    /** 管的是哪种协议(对应 app.models.&lt;provider&gt;.type) */
    String protocol();

    /**
     * 这个策略管得了这组选项吗 —— 决定这次请求由谁来处理。
     *
     * @param options 本次请求生效中的选项
     */
    boolean supports(ChatOptions options);

    /**
     * 请求侧:把联网搜索开关落到选项上。
     *
     * @param options 本次请求生效中的选项
     * @param cfg     该 provider 的联网搜索配置
     * @return 落好开关的选项(其余参数原样保留)
     */
    ChatOptions enable(ChatOptions options, WebSearchConfig cfg);

    /**
     * 响应侧:把这次搜索的来源取出来。
     *
     * <p>⚠️ 来源挂在<b>响应级</b>的 metadata 上,不是消息 metadata ——
     * 而且往往挂在一个「没有正文」的 chunk 上(那个 chunk 会被正文过滤器丢掉),
     * 所以要在丢之前捞。
     *
     * @param response 模型响应
     * @return 来源列表(这次没联网 / 厂商没回来源 → 空列表)
     */
    List<ChatSource> sourcesOf(ChatResponse response);
}
