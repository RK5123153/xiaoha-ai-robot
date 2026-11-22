package com.quanxiaoha.xiaohaairobot.tools;

import com.quanxiaoha.xiaohaairobot.config.WeatherClient;
import com.quanxiaoha.xiaohaairobot.config.WeatherClient.WeatherDay;
import com.quanxiaoha.xiaohaairobot.config.WeatherClient.WeatherNow;
import lombok.extern.slf4j.Slf4j;
import org.springframework.ai.tool.annotation.Tool;
import org.springframework.ai.tool.annotation.ToolParam;
import org.springframework.stereotype.Component;

import java.util.List;
import java.util.stream.Collectors;

/**
 * 天气工具 —— 让模型能回答「今天天气怎么样」,数据来自 {@link WeatherClient}(wttr.in,不用 key)。
 *
 * <p>返回给人能直接念的中文句子而不是原始 JSON;失败不抛异常,返回「暂时查不到」—— 抛异常模型只会看到英文堆栈,反而胡编。
 */
@Slf4j
@Component
public class WeatherTools implements AiTool {

    private final WeatherClient weatherClient;

    public WeatherTools(WeatherClient weatherClient) {
        this.weatherClient = weatherClient;
    }

    @Override
    public String toolName() {
        return "weather";
    }

    @Override
    public String toolDescription() {
        return "查询某个城市的实时天气和今天的气温(实况 + 最高/最低温)";
    }

    @Override
    public String toolLabel() {
        return "天气";
    }

    /**
     * 查询当前天气。
     *
     * @param city 城市名(中文或英文均可)
     */
    @Tool(description = """
            查询某个城市当前的天气实况和今天的最高/最低气温。
            当用户问「天气怎么样」「今天多少度」「外面冷不冷」「北京天气如何」这类问题时,
            调用这个工具查实时数据,不要凭记忆回答 —— 天气是实时信息,你不知道今天的情况。""")
    public String getCurrentWeather(
            @ToolParam(description = "要查询的城市名,中文或英文都可以,例如「北京」「上海」「Shanghai」。用户没提城市时填「北京」")
            String city) {
        try {
            WeatherNow now = weatherClient.current(city);
            String text = "%s当前天气:%s,气温 %d℃(体感 %d℃),湿度 %d%%,风速 %d km/h;今天 %d℃ ~ %d℃"
                    .formatted(now.city(), now.condition(), now.tempC(), now.feelsLikeC(),
                            now.humidity(), now.windKph(), now.minTempC(), now.maxTempC());
            log.info("[tool] weather.getCurrentWeather -> {}", text);
            return text;
        }
        catch (RuntimeException e) {
            log.warn("[tool] weather.getCurrentWeather 失败 city={}: {}", city, e.getMessage());
            return "暂时查不到「%s」的天气(%s),请告诉用户稍后再试。".formatted(city, e.getMessage());
        }
    }

    /**
     * 查询未来几天的天气预报。
     *
     * @param city 城市名(中文或英文均可)
     */
    @Tool(description = """
            查询某个城市未来几天的天气预报(每天的天气状况和最高/最低气温)。
            当用户问「未来几天天气」「明天下不下雨」「这周末天气如何」「接下来一周热不热」时,
            调用这个工具查预报数据,不要凭记忆回答。""")
    public String getWeatherForecast(
            @ToolParam(description = "要查询的城市名,中文或英文都可以,例如「北京」「上海」「Shanghai」。用户没提城市时填「北京」")
            String city) {
        try {
            List<WeatherDay> days = weatherClient.forecast(city);
            if (days.isEmpty()) {
                return "暂时查不到「%s」的天气预报,请告诉用户稍后再试。".formatted(city);
            }
            String detail = days.stream()
                    .map(d -> "%s %s %d℃~%d℃".formatted(d.date(), d.condition(), d.minTempC(), d.maxTempC()))
                    .collect(Collectors.joining(";"));
            String text = "%s未来%d天天气预报:%s".formatted(city, days.size(), detail);
            log.info("[tool] weather.getWeatherForecast -> {}", text);
            return text;
        }
        catch (RuntimeException e) {
            log.warn("[tool] weather.getWeatherForecast 失败 city={}: {}", city, e.getMessage());
            return "暂时查不到「%s」的天气预报(%s),请告诉用户稍后再试。".formatted(city, e.getMessage());
        }
    }
}
