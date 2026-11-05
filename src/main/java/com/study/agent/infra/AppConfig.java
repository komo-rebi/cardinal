package com.study.agent.infra;

import com.study.agent.chat.domain.port.ChatClient;
import com.study.agent.chat.domain.port.Tool;
import com.study.agent.chat.domain.model.LlmEndpoint;
import com.study.agent.chat.adapter.llm.OpenAiCompatChatClient;
import com.study.agent.chat.adapter.tool.CalculatorTool;
import com.study.agent.chat.adapter.tool.GeocodeTool;
import com.study.agent.chat.adapter.tool.WeatherForecastTool;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/**
 * 装配根（Composition Root）：把各领域的 Port 与实现在这里接起来（ADR-0003）。
 * 领域内只见接口，实现类由本配置注册为 bean；换实现只改这里，业务代码不动。
 */
@Configuration
@EnableConfigurationProperties(LlmProperties.class)
public class AppConfig {

    /** ChatClient Port 实现：按 llm.protocol 装配（openai=DeepSeek/GLM 兼容端点；anthropic=Claude Messages API）。
     *  换协议 = 改一个配置项，业务代码零改动——Port/Adapter 的直接收益。 */
    @Bean
    public ChatClient chatClient(LlmProperties properties) {
        // LlmEndpoint 构造器会校验必填项，缺 apiKey 直接启动失败（fail fast）
        LlmEndpoint endpoint = new LlmEndpoint(
                properties.baseUrl(), properties.apiKey(), properties.timeoutSeconds());
        return switch (properties.protocolOrDefault()) {
            case "anthropic" -> new com.study.agent.chat.adapter.llm.AnthropicChatClient(endpoint);
            default -> new OpenAiCompatChatClient(endpoint);
        };
    }

    /** Tool Port 的第一实现：计算器（学习计划 3-1 验证工具）。新增工具 = 加 bean，ChatAppService 自动收集。 */
    @Bean
    public Tool calculatorTool() {
        return new CalculatorTool();
    }

    /** 天气工具族（3-2 串联工具之一）：城市名 → 坐标。Open-Meteo 免费 API，无 key。 */
    @Bean
    public Tool geocodeTool() {
        return new GeocodeTool();
    }

    /** 天气工具族（3-2 串联工具之二）：坐标 → 天气预报。入参依赖 geocode 的产出，模型必须两跳串联。 */
    @Bean
    public Tool weatherForecastTool() {
        return new WeatherForecastTool();
    }
}
