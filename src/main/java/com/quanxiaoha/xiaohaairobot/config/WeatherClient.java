package com.quanxiaoha.xiaohaairobot.config;

import com.fasterxml.jackson.databind.JsonNode;
import com.quanxiaoha.xiaohaairobot.support.JsonSupport;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.client.JdkClientHttpRequestFactory;
import org.springframework.stereotype.Component;
import org.springframework.web.client.RestClient;

import java.net.http.HttpClient;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * 天气查询客户端 —— wttr.in 的协议细节集中在这里,工具层不用关心 HTTP 路径和 JSON 字段名。
 *
 * <p>⚠️ 查不到地点时不是 404:服务照样返回 200 + JSON,但 body 里是
 * {@code {"error":[{"msg":"Unknown location; please try..."}]}} —— 不检查这个字段,上层只会看到空响应。
 */
@Component
public class WeatherClient {

    private static final Logger log = LoggerFactory.getLogger(WeatherClient.class);

    private final WeatherProperties props;

    /** 复用的 HTTP 客户端(每次调用新建一个 = 每次新建一个连接池) */
    private final RestClient restClient;

    public WeatherClient(WeatherProperties props) {
        this.props = props;
        JdkClientHttpRequestFactory factory = new JdkClientHttpRequestFactory(
                HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build());
        factory.setReadTimeout(Duration.ofSeconds(props.getTimeoutSeconds()));
        this.restClient = RestClient.builder()
                .baseUrl(props.getBaseUrl())
                .requestFactory(factory)
                .build();
    }

    /**
     * 当前的天气实况。
     *
     * @param city       城市名(中文或英文均可);空则用配置的默认城市
     * @param area       实际命中的地点名(服务会把「上海」解析成「Pootung / Shanghai」)
     * @param condition  天气状况(中文,按 WMO 天气码映射)
     * @param tempC      当前温度(摄氏度)
     * @param feelsLikeC 体感温度(摄氏度)
     * @param humidity   相对湿度(%)
     * @param windKph    风速(公里/小时)
     * @param minTempC   当天最低温(摄氏度)
     * @param maxTempC   当天最高温(摄氏度)
     */
    public record WeatherNow(String city,
                             String area,
                             String condition,
                             int tempC,
                             int feelsLikeC,
                             int humidity,
                             int windKph,
                             int minTempC,
                             int maxTempC) {
    }

    /**
     * 某一天的预报。
     *
     * @param date      日期(yyyy-MM-dd)
     * @param condition 天气状况(中文)
     * @param minTempC  当天最低温(摄氏度)
     * @param maxTempC  当天最高温(摄氏度)
     */
    public record WeatherDay(String date, String condition, int minTempC, int maxTempC) {
    }

    /**
     * 查当前天气。
     *
     * @throws WeatherException 上游失败(连不上 / 地点不存在 / 返回不是 JSON)
     */
    public WeatherNow current(String city) {
        String useCity = (city == null || city.isBlank()) ? props.getDefaultCity() : city.trim();
        JsonNode root = fetch(useCity);

        JsonNode current = root.path("current_condition").path(0);
        JsonNode today = root.path("weather").path(0);

        String area = resolveArea(root);
        String condition = conditionOf(current);

        WeatherNow now = new WeatherNow(
                useCity,
                area,
                condition,
                current.path("temp_C").asInt(0),
                current.path("FeelsLikeC").asInt(0),
                current.path("humidity").asInt(0),
                current.path("windspeedKmph").asInt(0),
                today.path("mintempC").asInt(0),
                today.path("maxtempC").asInt(0));

        log.info("[weather] 实况 city={} area={} {}℃ {} 湿度={}%", now.city(), now.area(),
                now.tempC(), now.condition(), now.humidity());
        return now;
    }

    /**
     * 查未来几天的预报(服务给 3 天就给 3 天)。
     *
     * @throws WeatherException 上游失败
     */
    public List<WeatherDay> forecast(String city) {
        String useCity = (city == null || city.isBlank()) ? props.getDefaultCity() : city.trim();
        JsonNode root = fetch(useCity);

        JsonNode days = root.path("weather");
        List<WeatherDay> out = new ArrayList<>();
        for (JsonNode day : days) {
            // 每天取中午(第 5 个小时段)作为当天代表 —— 凌晨的天气不代表白天
            JsonNode hourly = day.path("hourly");
            JsonNode noon = hourly.path(4);
            out.add(new WeatherDay(
                    day.path("date").asText(""),
                    conditionOf(noon),
                    day.path("mintempC").asInt(0),
                    day.path("maxtempC").asInt(0)));
        }
        log.info("[weather] 预报 city={} 天数={}", useCity, out.size());
        return out;
    }

    private JsonNode fetch(String city) {
        String raw;
        try {
            raw = restClient.get()
                    // 城市名要 URL 编码(中文城市名直接拼会 400),交给 UriBuilder 处理
                    .uri(uriBuilder -> uriBuilder
                            .path("/{city}")
                            .queryParam("format", "j1")
                            .queryParam("lang", props.getLang())
                            .build(city))
                    .retrieve()
                    .body(String.class);
        }
        catch (RuntimeException e) {
            throw new WeatherException("调用天气服务失败:" + e.getMessage(), e);
        }
        if (raw == null || raw.isBlank()) {
            throw new WeatherException("天气服务返回空响应");
        }

        JsonNode root = JsonSupport.readTree(raw);
        if (root == null) {
            // 地点不存在时 wttr.in 会返回一段纯文本,不是 JSON
            throw new WeatherException("天气服务返回的不是合法 JSON(城市名可能不被支持)");
        }

        // ⚠️ 查不到地点:HTTP 200,但 body 里有 error 节点 —— 不检查就是「空响应」
        JsonNode error = root.path("error");
        if (error.isArray() && !error.isEmpty()) {
            throw new WeatherException("查不到这个地点:" + error.get(0).path("msg").asText("未知错误"));
        }
        if (!root.path("current_condition").isArray() || root.path("current_condition").isEmpty()) {
            throw new WeatherException("天气服务没有返回天气数据");
        }
        return root;
    }

    /** 解析实际命中的地点名(服务会把「上海」解析成「Pootung / Shanghai」这种名字) */
    private static String resolveArea(JsonNode root) {
        JsonNode area = root.path("nearest_area").path(0);
        String areaName = area.path("areaName").path(0).path("value").asText("");
        String region = area.path("region").path(0).path("value").asText("");
        if (areaName.isBlank()) {
            return region;
        }
        return region.isBlank() ? areaName : areaName + "/" + region;
    }

    /**
     * 天气状况的中文描述 —— 优先按 <b>WMO 天气码</b>映射(服务返回的 {@code weatherDesc} 是英文,
     * {@code lang=zh} 对它不生效);码不认识时退回服务给的英文描述。
     */
    private static String conditionOf(JsonNode node) {
        String code = node.path("weatherCode").asText("");
        String mapped = WMO_CONDITIONS.get(code);
        if (mapped != null) {
            return mapped;
        }
        return node.path("weatherDesc").path(0).path("value").asText("未知");
    }

    /** WMO 天气码 → 中文描述(只收录常见的,够用即可) */
    private static final Map<String, String> WMO_CONDITIONS = Map.ofEntries(
            Map.entry("113", "晴"),
            Map.entry("116", "局部多云"),
            Map.entry("119", "多云"),
            Map.entry("122", "雾"),
            Map.entry("143", "薄雾"),
            Map.entry("176", "局部有雨"),
            Map.entry("179", "局部有雪"),
            Map.entry("182", "局部有雨夹雪"),
            Map.entry("185", "局部有冻毛毛雨"),
            Map.entry("200", "可能有雷阵雨"),
            Map.entry("227", "吹雪"),
            Map.entry("230", "暴风雪"),
            Map.entry("248", "雾凇"),
            Map.entry("260", "冻雾"),
            Map.entry("263", "局部小雨"),
            Map.entry("266", "小雨"),
            Map.entry("281", "冻毛毛雨"),
            Map.entry("284", "强冻毛毛雨"),
            Map.entry("293", "局部有雨"),
            Map.entry("296", "小雨"),
            Map.entry("299", "间歇性中雨"),
            Map.entry("302", "中雨"),
            Map.entry("305", "间歇性大雨"),
            Map.entry("308", "大雨"),
            Map.entry("311", "冻雨"),
            Map.entry("314", "中到大冻雨"),
            Map.entry("317", "小雨夹雪"),
            Map.entry("320", "中到大雨夹雪"),
            Map.entry("323", "局部小雪"),
            Map.entry("326", "小雪"),
            Map.entry("329", "局部中雪"),
            Map.entry("332", "中雪"),
            Map.entry("335", "局部大雪"),
            Map.entry("338", "大雪"),
            Map.entry("350", "冰粒"),
            Map.entry("353", "阵雨"),
            Map.entry("356", "中到大阵雨"),
            Map.entry("359", "暴雨"),
            Map.entry("362", "阵性雨夹雪"),
            Map.entry("365", "中到大阵性雨夹雪"),
            Map.entry("368", "阵性小雪"),
            Map.entry("371", "中到大阵性雪"),
            Map.entry("374", "阵性冰粒"),
            Map.entry("377", "中到大阵性冰粒"),
            Map.entry("386", "局部雷阵雨"),
            Map.entry("389", "中到大雷阵雨"),
            Map.entry("392", "局部雷阵雪"),
            Map.entry("395", "中到大雷阵雪"));

    /**
     * 天气服务调用失败 —— 单独一个异常类型,便于工具层翻译成「一句能直接说给用户听的话」。
     */
    public static class WeatherException extends RuntimeException {

        public WeatherException(String message) {
            super(message);
        }

        public WeatherException(String message, Throwable cause) {
            super(message, cause);
        }
    }
}
