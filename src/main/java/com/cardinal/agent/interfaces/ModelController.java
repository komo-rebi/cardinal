package com.cardinal.agent.interfaces;

import com.cardinal.agent.chat.domain.port.LlmChannelRepository;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;
import java.util.Map;

/**
 * 模型清单 HTTP 入口（兼容端点）：默认渠道的模型清单。
 *
 * 为什么要后端提供：模型 id 与渠道（base-url）强绑定——
 * 智谱 coding 渠道是 glm-5.3-flash（带点），火山 ark 是 glm-5-3-flash-260828（带横杠）。
 * 前端硬编码模型名 = 必然配错渠道（症状是上游报"key 不存在"，极具迷惑性）。
 *
 * 【多渠道时代】完整渠道清单走 GET /api/channels（前端渠道+模型两级下拉的数据源）；
 * 本端点保留为默认渠道的便捷读（老前端/CLI 兼容），数据源已从 application.yml 切到 llm_channel 表。
 */
@RestController
@RequestMapping("/api")
public class ModelController {

    private final LlmChannelRepository channels;

    public ModelController(LlmChannelRepository channels) {
        this.channels = channels;
    }

    @GetMapping("/models")
    public Map<String, Object> models() {
        LlmChannelRepository.ChannelView def = channels.findDefault();
        if (def == null) {
            return Map.of("defaultModel", "", "baseUrl", "", "models", List.of());
        }
        return Map.of(
                "defaultModel", def.models().isEmpty() ? "" : def.models().get(0),
                "baseUrl", def.baseUrl(),
                "models", def.models());
    }
}
