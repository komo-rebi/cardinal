package com.cardinal.agent.chat.adapter.tool;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.cardinal.agent.chat.domain.model.entity.ToolDefinition;
import com.cardinal.agent.chat.domain.port.Tool;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Tool 实现：坐标 → 天气预报（Open-Meteo Forecast API，免费无 key）。
 *
 * 学习计划 3-2 的串联工具之二：入参是 geocode 的产物（latitude/longitude），
 * 模型必须先点 geocode 再点本工具——天然的两跳工作流。
 *
 * 工具设计的核心技能在这里体现——【响应裁剪】：
 * API 原始响应有几十个字段（units/generationtime/elevation...），全部灌给模型 =
 * 浪费上下文 + 干扰理解。工具层负责翻译（WMO weather_code → 中文）和裁剪
 * （只留日期/天气/温度/降水概率），让模型"一眼看懂"。
 */
public class WeatherForecastTool implements Tool {

    private static final Logger log = LoggerFactory.getLogger(WeatherForecastTool.class);
    private static final ObjectMapper json = new ObjectMapper();
    private static final String API = "https://api.open-meteo.com/v1/forecast"
            + "?latitude=%s&longitude=%s"
            + "&current=temperature_2m,weather_code"
            + "&daily=weather_code,temperature_2m_max,temperature_2m_min,precipitation_probability_max"
            + "&timezone=auto&forecast_days=%s";

    @Override
    public ToolDefinition definition() {
        return new ToolDefinition(
                "weather_forecast",
                "查询指定经纬度的天气预报：当前实况温度/天气 + 未来几天的每日天气、最高最低温和降水概率。"
                        + "使用前需要先通过 geocode 工具把城市名转换为坐标。",
                "{\"type\":\"object\","
                        + "\"properties\":{"
                        + "\"latitude\":{\"type\":\"number\",\"description\":\"纬度，来自 geocode 工具\"},"
                        + "\"longitude\":{\"type\":\"number\",\"description\":\"经度，来自 geocode 工具\"},"
                        + "\"days\":{\"type\":\"integer\",\"description\":\"预报天数 1-7，默认 3，可选\"}"
                        + "},"
                        + "\"required\":[\"latitude\",\"longitude\"]}");
    }

    @Override
    public String execute(String argumentsJson) {
        double lat, lon;
        int days = 3; // 可选参数默认值：schema 里没写 required，模型不传也能工作
        try {
            JsonNode root = json.readTree(argumentsJson);
            lat = root.path("latitude").asDouble(Double.NaN);
            lon = root.path("longitude").asDouble(Double.NaN);
            int d = root.path("days").asInt(3);
            if (d >= 1 && d <= 7) {
                days = d;
            }
        } catch (Exception e) {
            return "参数不是合法 JSON: " + e.getMessage();
        }
        if (Double.isNaN(lat) || Double.isNaN(lon)) {
            return "缺少 latitude/longitude 参数（请先用 geocode 查询坐标）";
        }
        String url = API.formatted(lat, lon, days);
        log.info("[tool] weather_forecast 查询: ({}, {}) {} 天", lat, lon, days);
        String body = SimpleHttp.getJson(url);
        if (body == null) {
            return "天气服务调用失败（网络或服务不可用）";
        }
        try {
            JsonNode root = json.readTree(body);
            StringBuilder sb = new StringBuilder();
            // 当前实况
            JsonNode cur = root.path("current");
            if (!cur.isMissingNode()) {
                sb.append("当前(").append(cur.path("time").asText("")).append(")：")
                        .append(wmo(cur.path("weather_code").asInt(-1)))
                        .append("，").append(cur.path("temperature_2m").asDouble()).append("°C\n");
            }
            // 逐日预报（API 的 daily 是列式数组：time[0]/weather_code[0]/... 同下标对齐）
            JsonNode daily = root.path("daily");
            JsonNode times = daily.path("time");
            for (int i = 0; i < times.size(); i++) {
                sb.append(times.path(i).asText()).append(": ")
                        .append(wmo(daily.path("weather_code").path(i).asInt(-1)))
                        .append(" ").append(daily.path("temperature_2m_min").path(i).asDouble())
                        .append("~").append(daily.path("temperature_2m_max").path(i).asDouble())
                        .append("°C 降水概率").append(daily.path("precipitation_probability_max").path(i).asInt(0))
                        .append("%\n");
            }
            String out = sb.toString().trim();
            log.info("[tool] weather_forecast 结果 {} 字符", out.length());
            return out;
        } catch (Exception e) {
            return "天气响应解析失败: " + e.getMessage();
        }
    }

    /** WMO weather code → 中文（0 晴 / 1-3 多云梯度 / 45 雾 / 6x 雨 / 7x 雪 / 9x 雷暴…）。 */
    private static String wmo(int code) {
        return switch (code) {
            case 0 -> "晴";
            case 1 -> "基本晴";
            case 2 -> "局部多云";
            case 3 -> "阴";
            case 45, 48 -> "雾";
            case 51 -> "小毛毛雨";
            case 53 -> "毛毛雨";
            case 55 -> "大毛毛雨";
            case 56, 57 -> "冻毛毛雨";
            case 61 -> "小雨";
            case 63 -> "中雨";
            case 65 -> "大雨";
            case 66, 67 -> "冻雨";
            case 71 -> "小雪";
            case 73 -> "中雪";
            case 75 -> "大雪";
            case 77 -> "雪粒";
            case 80 -> "小阵雨";
            case 81 -> "阵雨";
            case 82 -> "强阵雨";
            case 85, 86 -> "阵雪";
            case 95 -> "雷暴";
            case 96, 99 -> "雷暴伴冰雹";
            default -> "天气代码" + code;
        };
    }
}
