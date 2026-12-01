package com.cardinal.agent.chat.domain.model.valueobj;

/**
 * 领域值对象：LLM 端点连接配置（不含 model —— model 是请求级参数，见 LlmRequest）。
 * 由 infra 层（EnvConfig）装配时构造，llm 领域不感知 .env 的存在。
 */
public record LlmEndpoint(String baseUrl, String apiKey, int timeoutSeconds) {

    public LlmEndpoint {
        if (baseUrl == null || baseUrl.isBlank()) {
            throw new IllegalArgumentException("LLM baseUrl 不能为空，请检查 .env 的 LLM_BASE_URL");
        }
        if (apiKey == null || apiKey.isBlank()) {
            throw new IllegalArgumentException("LLM apiKey 不能为空，请检查 .env 的 LLM_API_KEY");
        }
        if (timeoutSeconds <= 0) {
            throw new IllegalArgumentException("LLM timeoutSeconds 必须为正数，实际: " + timeoutSeconds);
        }
        // 统一去掉末尾斜杠，拼路径时不再关心它有没有
        baseUrl = baseUrl.endsWith("/") ? baseUrl.substring(0, baseUrl.length() - 1) : baseUrl;
    }
}
