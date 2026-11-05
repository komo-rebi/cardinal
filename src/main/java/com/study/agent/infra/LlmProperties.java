package com.study.agent.infra;

import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * 横切：LLM 配置项，类型安全地绑定 application.yml 的 llm.* 段。
 * 值来自 ${LLM_XXX} 占位符（环境变量 / .env / yml 默认值，见 DotEnv）。
 * 校验放在 llm 领域的 LlmEndpoint 构造器里（fail fast，缺 key 启动即报错）。
 *
 * models：同一通道上可切换的模型清单（逗号分隔，如 "glm-5.3-flash,glm-4.6"）。
 * 只用于前端下拉展示；真正发出去的 model 由请求参数决定（留空=用这里的默认 model）。
 * 为什么要它：模型 id 与通道强绑定（智谱 coding 通道是 glm-5.3-flash，火山 ark 是 glm-5-3-flash-260828），
 * 前端硬编码模型名必然配错通道 —— 清单由服务端声明，前端只负责显示。
 */
@ConfigurationProperties(prefix = "llm")
public record LlmProperties(
        String baseUrl,
        String model,
        String apiKey,
        int timeoutSeconds,
        String models,
        /** 通道协议：openai（默认，兼容 DeepSeek/GLM 等）| anthropic（Claude 及各家 anthropic 兼容端点）。 */
        String protocol
) {

    /** 协议归一：未配置时默认 openai（向后兼容：老配置零改动继续用）。 */
    public String protocolOrDefault() {
        String p = protocol == null || protocol.isBlank() ? "openai" : protocol.strip().toLowerCase();
        if (!"openai".equals(p) && !"anthropic".equals(p)) {
            throw new IllegalArgumentException("未知 llm.protocol: " + protocol + "（支持 openai / anthropic）");
        }
        return p;
    }

    /** 候选模型清单（去空白、去空项、去重）。 */
    public java.util.List<String> modelCandidates() {
        if (models == null || models.isBlank()) {
            return java.util.List.of();
        }
        return java.util.Arrays.stream(models.split(","))
                .map(String::trim)
                .filter(s -> !s.isEmpty())
                .distinct()
                .toList();
    }

    /** 当前部署的 LLM 通道（LlmChannel 聚合）：协议+endpoint+模型清单一体化，供领域层校验"模型属于通道"不变量。 */
    public com.study.agent.chat.domain.model.LlmChannel channel() {
        return new com.study.agent.chat.domain.model.LlmChannel(
                protocolOrDefault() + ":" + baseUrl, baseUrl, modelCandidates());
    }
}
