package com.study.agent.chat.domain.model;

import java.util.List;

/**
 * 领域对象：LLM 通道（LlmChannel）——不可变聚合。
 *
 * 【为什么存在】模型 id 与通道强绑定：智谱 coding 通道是 glm-5.3-flash（带点），
 * 火山 ark 通道是 glm-5-3-flash-260828（带横杠）。配错通道上游报
 * "The API key doesn't exist"——极具迷惑性：你以为是 key 错，其实是模型 id 不属于该通道。
 *
 * 【把坑变不变量】这条规则原本只活在文档和人脑里；现在通道自己守护它：
 * 请求发出前 validate(model)，非法模型在领域层收到人话报错，而不是等上游的迷惑性失败。
 *
 * 【为什么是聚合】通道与它的模型清单是一致性边界：清单变了，"哪些模型能用"跟着整体变化。
 * 当前单通道部署（endpoint + models 清单来自 application.yml），故实现为不可变读形态
 * （record）——聚合不必可变，但单机配置驱动的聚合天然不可变。
 */
public record LlmChannel(String id, String baseUrl, List<String> supportedModels) {

    public LlmChannel {
        supportedModels = List.copyOf(supportedModels);
    }

    /**
     * 不变量：模型 id 必须属于本通道。
     * model 为空表示"用通道默认"，跳过校验（由调用方补默认值）。
     *
     * @throws IllegalArgumentException 模型不属于本通道（人话报错，替代上游的 "API key doesn't exist"）
     */
    public void validate(String model) {
        if (model == null || model.isBlank()) {
            return;
        }
        if (!supportedModels.contains(model)) {
            throw new IllegalArgumentException(
                    "模型 " + model + " 不属于通道 " + id + "，该通道支持: " + supportedModels
                            + "（模型 id 与通道强绑定，跨通道配置会导致上游报 'API key doesn't exist' 类错误）");
        }
    }
}
