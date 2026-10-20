package com.study.agent.chat.domain.model;

/**
 * 领域值对象：一次补全响应。对应 design.md 的 ChatResponse 契约。
 *
 * 【本次目标】学习计划 1-2：除回复文本外，把 finish_reason 与协议原文一并带出（ADR-0008）
 * 【完成标准】调用方不做二次请求即可拿到 usage、finishReason、请求/响应 JSON
 *
 * @param message      assistant 回复（后续里程碑会含 tool_calls）
 * @param usage        token 用量；上游未返回时为 null
 * @param finishReason stop / length / tool_calls / content_filter；缺失时为 null
 * @param choiceCount  上游实际返回的候选条数（请求 n=2 但上游只支持 1 时，这里会说真话）
 * @param reasoningContent 推理模型的思考过程（reasoning_content / reasoning），无则 null；不回填进 messages
 * @param servedModel  响应体回显的模型名（上游实际服务的模型，可能与请求的 model 不同，如去掉日期后缀）
 * @param trace        协议原文与耗时；非 2xx 时不构造响应对象（直接抛异常）
 */
public record ChatResponse(
        ChatMessage message,
        TokenUsage usage,
        String finishReason,
        int choiceCount,
        String reasoningContent,
        String servedModel,
        LlmCallTrace trace
) {

    /** token 用量；usage 缺失时为 null。 */
    /** 用量。
     *
     * @param reasoningTokens 思考消耗的 token，**已包含在 completionTokens 里**，不是额外一笔；
     *                        只有推理模型且厂商提供 completion_tokens_details 时才有，否则为 null
     */
    public record TokenUsage(int promptTokens, int completionTokens, int totalTokens, Integer reasoningTokens) {
    }
}
