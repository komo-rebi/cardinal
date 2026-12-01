package com.cardinal.agent.chat.adapter.tool;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.cardinal.agent.chat.domain.model.entity.ToolDefinition;
import com.cardinal.agent.chat.domain.port.Tool;
import org.springframework.http.MediaType;
import org.springframework.web.client.RestClient;

import java.util.Map;

/**
 * 自定义工具的运行时形态：把一条 HTTP 配置（tool.http_json）包装成 Tool 端口。
 *
 * 执行语义（最通用、最低门槛的"自定义"）：
 * - 把模型点单的 argumentsJson 原样作为 JSON body POST 到配置的 URL——
 *   你的服务收到什么参数 = 模型点什么单；schema 描述写得越准，点单质量越高
 * - 响应体文本作为结果回填模型；截断 8000 字符防超长响应撑爆上下文
 * - 失败不抛异常，把原因作为字符串返回（Tool 端口契约：失败也要让模型看到，让它自纠）
 *
 * 安全边界：URL 由用户配置，模型只能操纵"参数"，不能改 URL；
 * 但参数内容可被模型操纵，学习项目不防 SSRF——生产应加内网地址黑名单/白名单。
 */
public class HttpTool implements Tool {

    /** 自定义工具的 HTTP 配置（tool.http_json 的结构）。扩展位：method/GET query 展开，暂只 POST。 */
    public record HttpConfig(String url, Map<String, String> headers) {
    }

    private static final int MAX_RESULT_CHARS = 8000;

    private final ToolDefinition definition;
    private final HttpConfig config;
    private final RestClient restClient;
    private final ObjectMapper mapper;

    public HttpTool(ToolDefinition definition, HttpConfig config, ObjectMapper mapper) {
        this.definition = definition;
        this.config = config;
        this.mapper = mapper;
        this.restClient = RestClient.builder()
                .defaultHeader("Accept", "application/json, text/plain, */*")
                .build();
    }

    @Override
    public ToolDefinition definition() {
        return definition;
    }

    @Override
    public String execute(String argumentsJson) {
        try {
            RestClient.RequestBodySpec spec = restClient.post()
                    .uri(config.url())
                    .contentType(MediaType.APPLICATION_JSON);
            if (config.headers() != null) {
                config.headers().forEach(spec::header);
            }
            String body = spec.body(argumentsJson == null ? "{}" : argumentsJson)
                    .retrieve()
                    .body(String.class);
            if (body == null || body.isBlank()) {
                return "（上游返回空响应）";
            }
            return abbreviate(body, MAX_RESULT_CHARS);
        } catch (Exception e) {
            String reason = e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage();
            return "HTTP 工具调用失败: " + reason;
        }
    }

    private static String abbreviate(String s, int max) {
        return s.length() <= max ? s : s.substring(0, max) + "…（截断，原长 " + s.length() + " 字符）";
    }
}
