package com.cardinal.agent.infra;

import com.cardinal.agent.chat.domain.port.Tool;
import com.cardinal.agent.chat.adapter.tool.CalculatorTool;
import com.cardinal.agent.chat.adapter.tool.GeocodeTool;
import com.cardinal.agent.chat.adapter.tool.WeatherForecastTool;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/**
 * 装配根（Composition Root）：把各领域的 Port 与实现在这里接起来（ADR-0003）。
 * 领域内只见接口，实现类由本配置注册为 bean；换实现只改这里，业务代码不动。
 *
 * 【多渠道后】ChatClient 不再是单例 Bean——改为 ChatClientFactory 按渠道缓存创建
 * （adapter/llm/ChatClientFactory），应用服务请求时按 channelId 取用。
 */
@Configuration
@EnableConfigurationProperties(LlmProperties.class)
public class AppConfig {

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
