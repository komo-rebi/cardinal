package com.study.agent.infra;

import com.study.agent.chat.domain.port.ChatClient;
import com.study.agent.chat.domain.port.Tool;
import com.study.agent.chat.domain.model.LlmEndpoint;
import com.study.agent.chat.adapter.llm.OpenAiCompatChatClient;
import com.study.agent.chat.adapter.tool.CalculatorTool;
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

    /** ChatClient Port 的第一实现：OpenAI 兼容端点（DeepSeek 等）。 */
    @Bean
    public ChatClient chatClient(LlmProperties properties) {
        // LlmEndpoint 构造器会校验必填项，缺 apiKey 直接启动失败（fail fast）
        LlmEndpoint endpoint = new LlmEndpoint(
                properties.baseUrl(), properties.apiKey(), properties.timeoutSeconds());
        return new OpenAiCompatChatClient(endpoint);
    }

    /** Tool Port 的第一实现：计算器（学习计划 3-1 验证工具）。新增工具 = 加 bean，ChatAppService 自动收集。 */
    @Bean
    public Tool calculatorTool() {
        return new CalculatorTool();
    }
}
