package com.quanxiaoha.xiaohaairobot.config;

import com.quanxiaoha.xiaohaairobot.utils.JsonUtil;
import org.springframework.context.annotation.Configuration;
import tools.jackson.databind.ObjectMapper;

/**
 * 初始化 {@link JsonUtil} —— 让它和 Spring 容器共用同一个 ObjectMapper。
 *
 * <p>为什么要这么绕:HTTP 响应是用容器里那个 mapper 序列化的(带 {@link JacksonConfig} 的
 * 日期格式、时区等设置),而 {@code JsonUtil} 自己 new 了一个 —— 两边配置不一样的话,
 * 同一份数据会出现「接口里是这种格式、日志里是另一种格式」。
 *
 * <p>⚠️ 构造器注入 {@code ObjectMapper} 会顺带把容器里的 mapper 提前创建出来
 * (它是个懒 bean,不主动拿的话可能到第一次用才建)。这没问题,只是启动快了一点点。
 */
@Configuration
public class JsonUtilInitializer {

    public JsonUtilInitializer(ObjectMapper objectMapper) {
        JsonUtil.init(objectMapper);
    }
}
