package com.study.agent.interfaces;

import com.study.agent.infra.LlmProperties;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;
import java.util.Map;

/**
 * 模型清单 HTTP 入口：前端模型下拉的数据源。
 *
 * 为什么要后端提供：模型 id 与通道（base-url）强绑定——
 * 智谱 coding 通道是 glm-5.3-flash（带点），火山 ark 是 glm-5-3-flash-260828（带横杠）。
 * 前端硬编码模型名 = 必然配错通道（症状是上游报"key 不存在"，极具迷惑性）。
 * 清单由服务端声明，前端只负责显示 + 允许覆盖（请求参数 model 留空即用默认）。
 */
@RestController
@RequestMapping("/api")
public class ModelController {

    private final LlmProperties properties;

    public ModelController(LlmProperties properties) {
        this.properties = properties;
    }

    @GetMapping("/models")
    public Map<String, Object> models() {
        // 默认模型永远在第一位；候选清单去重后追加
        List<String> models = new java.util.ArrayList<>();
        if (properties.model() != null && !properties.model().isBlank()) {
            models.add(properties.model());
        }
        properties.modelCandidates().stream().filter(m -> !models.contains(m)).forEach(models::add);
        return Map.of(
                "defaultModel", properties.model() == null ? "" : properties.model(),
                "baseUrl", properties.baseUrl() == null ? "" : properties.baseUrl(),
                "models", models);
    }
}
