package com.cardinal.agent.chat.domain.model.valueobj;

/**
 * 值对象：计费（一次大模型调用的用量账目）。
 *
 * 【它挂在谁身上】只挂在 {@link SessionNode.LlmCall} 节点上——每次 LLM 调用单独计费一次，
 * 工具调用/用户输入没有这个概念（不花钱）。这就是"账本跟调用走"的落法。
 *
 * 【requestedModel vs servedModel】请求里写的模型 ≠ 上游实际服务的模型（上游可能去掉日期后缀）。
 * 排查计费问题时以 servedModel 为准——两个字段都留，缺一不可。
 *
 * 【为什么是值对象】不可变、无身份、属性全等即等价：两份一样的账目互换没有任何区别。
 *
 * @param requestedModel  请求里写的模型 id
 * @param servedModel     上游实际服务的模型 id（响应回显）
 * @param promptTokens    输入 token
 * @param completionTokens 输出 token（含 reasoningTokens，不是额外一笔）
 * @param totalTokens     总 token
 * @param reasoningTokens 思考消耗（仅推理模型且厂商提供时才有，否则 null）
 * @param finishReason    终止原因：stop / length / tool_calls / content_filter，缺失为 null
 * @param elapsedMillis   本次调用耗时（毫秒）
 */
public record Usage(
        String requestedModel,
        String servedModel,
        Integer promptTokens,
        Integer completionTokens,
        Integer totalTokens,
        Integer reasoningTokens,
        String finishReason,
        Integer elapsedMillis
) {

    /** 工厂：由一次调用产出（LlmReply）+ 请求侧信息组装。reply 为 null（理论不发生）时全 null 账目。 */
    public static Usage of(String requestedModel, LlmReply reply) {
        if (reply == null) {
            return new Usage(requestedModel, null, null, null, null, null, null, null);
        }
        LlmCallTrace trace = reply.trace();
        return new Usage(
                requestedModel,
                reply.servedModel(),
                reply.promptTokens(),
                reply.completionTokens(),
                reply.totalTokens(),
                reply.reasoningTokens(),
                reply.finishReason(),
                trace == null ? null : (int) trace.elapsedMillis());
    }
}
