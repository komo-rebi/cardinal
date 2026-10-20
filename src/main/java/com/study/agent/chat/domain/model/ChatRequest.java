package com.study.agent.chat.domain.model;

import java.util.List;

/**
 * 领域值对象：一次补全请求。对应 design.md 的 ChatRequest 契约。
 *
 * 【本次目标】学习计划 1-2：把 OpenAI 兼容协议的可调参数暴露出来，供界面实验（ADR-0008）
 * 【完成标准】每个字段为 null 时该字段不发送给上游（由服务端取默认值）
 *
 * 字段说明见 docs/llm参数速查.md。
 */
public record ChatRequest(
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
        String user
) {

    /** 紧凑构造器：防御性拷贝为不可变列表，外部改不动已发出的请求。 */
    public ChatRequest {
        messages = List.copyOf(messages);
        stop = stop == null ? null : List.copyOf(stop);
    }
}
