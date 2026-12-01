package com.cardinal.agent.chat.domain.model.valueobj;

import java.util.List;

import com.cardinal.agent.chat.domain.model.entity.ToolDefinition;

/**
 * 值对象：一次大模型调用的请求（发给模型的东西）。
 *
 * 组装来源：投影出的历史消息（{@link Session#projectToMessages}）+ system 人设 + agent 工具白名单解析出的说明书 + 采样参数。
 * 字段为 null = 不发送该字段，上游取默认值（不是"发一个 null 过去"）。
 */
public record LlmRequest(
        String model,
        List<ChatMessage> messages,
        Double temperature,
        Integer maxTokens,
        Double topP,
        Integer n,
        List<String> stop,
        Double presencePenalty,
        Double frequencyPenalty,
        Long seed,
        String user,
        List<ToolDefinition> tools
) {

    /** 紧凑构造器：防御性拷贝为不可变列表，外部改不动已发出的请求。 */
    public LlmRequest {
        messages = List.copyOf(messages);
        stop = stop == null ? null : List.copyOf(stop);
        tools = tools == null ? null : List.copyOf(tools);
    }
}
