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
 * 天气查询客户端 —— 把「天气服务的协议细节」集中在一个地方。
 *
 * <p><b>为什么抽出来</b>:工具层({@code WeatherTools})只该关心「模型问什么、我答什么」,
 * 不该知道 HTTP 路径长什么样、返回的 JSON 字段叫什么。协议一变只改这里。
 *
 * <p><b>数据源:wttr.in</b>(不用 key、不用注册):
 * <pre>
 *   GET https://wttr.in/{城市}?format=j1&amp;lang=zh
 * </pre>
 * 返回的 JSON 结构(实测):
 * <pre>
 *   {
 *     "current_condition": [ { "temp_C":"13", "FeelsLikeC":"12", "humidity":"78",
 *                             "windspeedKmph":"11", "weatherCode":"353",
 *                             "weatherDesc":[{"value":"Light rain shower"}], ... } ],
 *     "nearest_area":      [ { "areaName":[{"value":"Pootung"}], "region":[{"value":"Shanghai"}], ... } ],
 *     "weather":           [ { "date":"2026-11-16", "maxtempC":"19", "mintempC":"13",
 *                             "hourly":[...], "astronomy":[{"sunrise":"06:00 AM",...}] } , ... 共 3 天 ]
 *   }
 * </pre>
 *
 * <p>⚠️ <b>查不到地点时不是 404</b>:服务照样返回 200 + JSON,但内容是
 * {@code {"error":[{"msg":"Unknown location; please try..."}]}} —— 不检查这个字段,
 * 上层只会看到一个空响应,排查起来很费劲。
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
     * @param city 城市名(中文或英文均可);空则用配置的默认城市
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
     * @param date    日期(yyyy-MM-dd)
     * @param condition 天气状况(中文)
     * @param minTempC 最低温(℃)
     * @param maxTempC 最高温(℃)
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
            // 每天挑中午(第 5 个小时段)的天气作为当天的代表 —— 凌晨的天气不代表白天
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

    /** 调一次天气服务,返回解析好的 JSON 树 */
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
     * 天气状况的中文描述。
     *
     * <p>优先按 <b>WMO 天气码</b>映射(服务返回的 {@code weatherDesc} 是英文,
     * 而且 {@code lang=zh} 对它也不生效,实测仍是英文)—— 映射表覆盖了常见码。
     * 码不认识时退回服务给的英文描述。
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
     * 天气服务调用失败。
     *
     * <p>单独一个异常类型,是为了让工具层能把它翻译成「一句能直接说给用户听的话」,
     * 而不是把堆栈甩给模型。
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
