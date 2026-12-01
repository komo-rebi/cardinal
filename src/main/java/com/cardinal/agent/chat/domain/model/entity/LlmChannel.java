package com.cardinal.agent.chat.domain.model.entity;

import java.util.List;

import com.cardinal.agent.chat.domain.model.valueobj.LlmEndpoint;

/**
 * 聚合根：LLM 渠道（LlmChannel）——连接配置 + 模型清单的一体化一致性边界。
 *
 * 【为什么存在】模型 id 与渠道强绑定：智谱 coding 通道是 glm-5.3-flash（带点），
 * 火山 ark 通道是 glm-5-3-flash-260828（带横杠）。配错渠道上游报
 * "The API key doesn't exist"——极具迷惑性：你以为是 key 错，其实是模型 id 不属于该渠道。
 *
 * 【把坑变不变量】这条规则原本只活在文档和人脑里；现在渠道自己守护它：
 * 请求发出前 {@link #validate}，非法模型在领域层收到人话报错，而不是等上游的迷惑性失败。
 *
 * 【聚合职责】一个渠道 = 能连通的一组事实（端点、协议、key、超时）+ 它能用的模型清单。
 * 清单变了，"哪些模型能用"跟着整体变化——所以收在同一个聚合里。
 * 支持多渠道并存（数据库 llm_channel 表，界面化管理），其中恰好一个标记 default。
 *
 * 【record 形态】配置驱动的聚合天然不可变：改配置 = 落库一条新值，下次加载即生效。
 */
public record LlmChannel(
        String id,
        String name,
        String baseUrl,
        String protocol,
        String apiKey,
        List<String> supportedModels,
        int timeoutSeconds,
        boolean defaultChannel
) {

    /** 支持的协议：openai（DeepSeek/GLM/火山等兼容端点）| anthropic（Claude Messages API）。 */
    public static final List<String> PROTOCOLS = List.of("openai", "anthropic");

    public LlmChannel {
        supportedModels = List.copyOf(supportedModels);
        if (name == null || name.isBlank()) {
            throw new IllegalArgumentException("渠道 name 不能为空");
        }
        if (protocol == null || !PROTOCOLS.contains(protocol.strip().toLowerCase())) {
            throw new IllegalArgumentException("渠道 protocol 必须是 openai 或 anthropic，收到: " + protocol);
        }
        protocol = protocol.strip().toLowerCase();
        if (supportedModels.isEmpty()) {
            throw new IllegalArgumentException("渠道 " + name + " 至少要配置一个模型");
        }
        // baseUrl/apiKey/timeout 的校验在 endpoint() 构造 LlmEndpoint 时统一做（同一规则，不写两份）
    }

    /** 渠道连接端点（发请求用的连接三件套）。构造失败 = 配置错误，人话报错。 */
    public LlmEndpoint endpoint() {
        return new LlmEndpoint(baseUrl, apiKey, timeoutSeconds);
    }

    /** 渠道默认模型（清单第一个）：请求没指定模型时用它。 */
    public String defaultModel() {
        return supportedModels.get(0);
    }

    /**
     * 不变量：模型 id 必须属于本渠道。
     * model 为空表示"用渠道默认"，跳过校验（由调用方补默认值）。
     *
     * @throws IllegalArgumentException 模型不属于本渠道（人话报错，替代上游的 "API key doesn't exist"）
     */
    public void validate(String model) {
        if (model == null || model.isBlank()) {
            return;
        }
        if (!supportedModels.contains(model)) {
            throw new IllegalArgumentException(
                    "模型 " + model + " 不属于渠道 " + name + "，该渠道支持: " + supportedModels
                            + "（模型 id 与渠道强绑定，跨渠道配置会导致上游报 'API key doesn't exist' 类错误）");
        }
    }

    /** key 的打码展示形态（列表/详情回显用）：只露前 6 位，完整 key 不出服务端。 */
    public String maskedKey() {
        if (apiKey == null || apiKey.length() <= 6) {
            return "****";
        }
        return apiKey.substring(0, 6) + "****";
    }
}
