package com.cardinal.agent.chat.adapter.tool;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.cardinal.agent.chat.domain.model.entity.ToolDefinition;
import com.cardinal.agent.chat.domain.port.Tool;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;

/**
 * Tool 实现：城市名 → 经纬度坐标（Open-Meteo Geocoding API，免费无 key）。
 *
 * 学习计划 3-2 的串联工具之一：模型查天气要先拿坐标——
 * 这个工具本身"没用"，它的价值是和 weather_forecast 组成两跳工作流，
 * 验证"一次任务跨多个工具串联"（多轮点单的动机）。
 *
 * 展示的工具设计要点：
 * - description 写明"查天气前先用我"——引导模型形成正确调用顺序
 * - 结果输出紧凑 JSON（只留模型需要的字段），不做无用信息灌水
 * - 查不到城市返回失败说明而非空串（fail-visible，模型知情后可换词重试）
 */
public class GeocodeTool implements Tool {

    private static final Logger log = LoggerFactory.getLogger(GeocodeTool.class);
    private static final ObjectMapper json = new ObjectMapper();
    private static final String API = "https://geocoding-api.open-meteo.com/v1/search?name=%s&count=1&language=zh";

    @Override
    public ToolDefinition definition() {
        return new ToolDefinition(
                "geocode",
                "把城市名转换为经纬度坐标。查询天气前必须先用本工具获取城市的 latitude 和 longitude，"
                        + "再用 weather_forecast 查询预报。支持中文或英文城市名。",
                "{\"type\":\"object\","
                        + "\"properties\":{"
                        + "\"city\":{\"type\":\"string\",\"description\":\"城市名，如 北京 / 上海 / Beijing\"}"
                        + "},"
                        + "\"required\":[\"city\"]}");
    }

    @Override
    public String execute(String argumentsJson) {
        String city;
        try {
            JsonNode root = json.readTree(argumentsJson);
            city = root.path("city").asText("");
        } catch (Exception e) {
            return "参数不是合法 JSON: " + e.getMessage();
        }
        if (city.isBlank()) {
            return "缺少 city 参数";
        }
        String url = API.formatted(URLEncoder.encode(city, StandardCharsets.UTF_8));
        log.info("[tool] geocode 查询: {}", city);
        String body = SimpleHttp.getJson(url);
        if (body == null) {
            return "地理编码服务调用失败（网络或服务不可用）";
        }
        try {
            JsonNode hit = json.readTree(body).path("results").path(0);
            if (hit.isMissingNode() || hit.isNull()) {
                // fail-visible：让模型知道没查到，它可以换个写法重试或直接告知用户
                return "未找到城市: " + city + "（可尝试英文拼写）";
            }
            String compact = "{" +
                    "\"city\":\"" + hit.path("name").asText(city) + "\"," +
                    "\"country\":\"" + hit.path("country").asText("") + "\"," +
                    "\"admin1\":\"" + hit.path("admin1").asText("") + "\"," +
                    "\"latitude\":" + hit.path("latitude").asDouble() + "," +
                    "\"longitude\":" + hit.path("longitude").asDouble() +
                    "}";
            log.info("[tool] geocode 结果: {}", compact);
            return compact;
        } catch (Exception e) {
            return "地理编码响应解析失败: " + e.getMessage();
        }
    }
}
