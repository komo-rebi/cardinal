package com.cardinal.agent.chat.domain.model.valueobj;

/**
 * 值对象：一次大模型调用的完整产出（返回 + 账目原材料）。
 *
 * 应用层拿到它之后做两件事：
 * 1. 取 {@link #response()} 判断走向——说话（TextAnswer）则本轮结束；点单（ToolCallRequest）则执行工具再调；
 * 2. {@link com.cardinal.agent.chat.domain.model.valueobj.Usage#of} 把账目字段收拢成计费值对象，存进树上节点。
 *
 * @param response         模型返回（两类之一，见 {@link LlmResponse}；思考过程在 TextAnswer 里）
 * @param finishReason     终止原因：stop / length / tool_calls / content_filter，缺失为 null
 * @param choiceCount      上游实际返回的候选条数（请求 n=2 但上游只支持 1 时，这里说真话）
 * @param servedModel      上游实际服务的模型名（可能与请求的 model 不同）
 * @param promptTokens     输入 token（上游未返回时 null）
 * @param completionTokens 输出 token
 * @param totalTokens      总 token
 * @param reasoningTokens  思考消耗（已含在 completionTokens 里）
 * @param trace            协议原文与耗时；非 2xx 时不构造本对象（直接抛异常）
 */
public record LlmReply(
        LlmResponse response,
        String finishReason,
        int choiceCount,
        String servedModel,
        Integer promptTokens,
        Integer completionTokens,
        Integer totalTokens,
        Integer reasoningTokens,
        LlmCallTrace trace
) {

    /** 正文便捷读取（TextAnswer 的 content；点单返回时为 null）。 */
    public String content() {
        return response instanceof LlmResponse.TextAnswer t ? t.content() : null;
    }

    /** 思考过程便捷读取（TextAnswer 的 reasoningContent；点单返回时为 null）。 */
    public String reasoningContent() {
        return response instanceof LlmResponse.TextAnswer t ? t.reasoningContent() : null;
    }

    /** 点单便捷读取（ToolCallRequest 的 calls；说话返回时为 null）。 */
    public java.util.List<ToolCall> toolCalls() {
        return response instanceof LlmResponse.ToolCallRequest r ? r.calls() : null;
    }
}
