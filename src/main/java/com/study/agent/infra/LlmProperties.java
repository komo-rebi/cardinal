package com.study.agent.infra;

import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * 横切：LLM 配置项，类型安全地绑定 application.yml 的 llm.* 段。
 * 值来自 ${LLM_XXX} 占位符（环境变量 / .env / yml 默认值，见 DotEnv）。
 * 校验放在 llm 领域的 LlmEndpoint 构造器里（fail fast，缺 key 启动即报错）。
 */
@ConfigurationProperties(prefix = "llm")
public record LlmProperties(
        String baseUrl,
        String model,
        String apiKey,
        int timeoutSeconds
) {
}
