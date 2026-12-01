package com.cardinal.agent.chat.application;

import com.fasterxml.jackson.annotation.JsonSubTypes;
import com.fasterxml.jackson.annotation.JsonTypeInfo;

/**
 * 一次提问编排过程中发生的事件（循环事件化的核心词汇表）。
 *
 * 【为什么存在】过去循环体里"做事"与"记账"长在一起：timeline.add 散布在循环中，
 * 唯一观察者是 HTTP 调用方且必须等整轮结束。事件化后循环只负责广播"发生了什么"，
 * 谁来消费（timeline 收集器 / SSE 推流 / 将来的审批门、审计）都是订阅者的事——
 * 循环不再为展示写一行代码。对标 pi 的 AgentEvent / dsh 的 session.append 事件溯源。
 *
 * 【发射时序】（即 timeline 的天然顺序）
 *   AskStarted → [MessageCompleted → (ToolCallStarted → ToolCallCompleted)* → MessageCompleted …]*
 *   → AssistantSaved → AgentCompleted(result)
 *   异常路径：任何一步抛出 → AgentFailed（SSE 端点补发）。
 *
 * 【序列化】SSE data 里自带 type 字段（snake_case），前端 JSON.parse 后按 type 分发。
 * 【刻意选择】进程内 Consumer 回调，不引入 MQ/EventBus——同线程零依赖，背压天然为同步；
 * 将来要跨进程再把 sink 换实现，循环代码不动。
 */
@JsonTypeInfo(use = JsonTypeInfo.Id.NAME, property = "type", include = JsonTypeInfo.As.PROPERTY)
@JsonSubTypes({
        @JsonSubTypes.Type(value = ChatEvent.AskStarted.class, name = "ask_started"),
        @JsonSubTypes.Type(value = ChatEvent.MessageDelta.class, name = "message_delta"),
        @JsonSubTypes.Type(value = ChatEvent.MessageCompleted.class, name = "message_completed"),
        @JsonSubTypes.Type(value = ChatEvent.ToolCallStarted.class, name = "tool_call_started"),
        @JsonSubTypes.Type(value = ChatEvent.ToolCallCompleted.class, name = "tool_call_completed"),
        @JsonSubTypes.Type(value = ChatEvent.BudgetExceeded.class, name = "budget_exceeded"),
        @JsonSubTypes.Type(value = ChatEvent.AssistantSaved.class, name = "assistant_saved"),
        @JsonSubTypes.Type(value = ChatEvent.AgentCompleted.class, name = "agent_completed"),
        @JsonSubTypes.Type(value = ChatEvent.AgentFailed.class, name = "agent_failed"),
})
public sealed interface ChatEvent {

    /** 提问开始（用户输入已入树）：对齐 timeline 的 user_in 条目。 */
    record AskStarted(String sessionId, String userMessage, String model, String channelName)
            implements ChatEvent {
    }

    /**
     * 一跳模型响应完成。kind: "text"（说话，循环将收尾）| "tool_calls"（点单，继续循环）。
     * traceJson = 协议原文（detail 展示用）；不含 usage——计费在最终 AgentCompleted 里，中间事件瘦身。
     */
    record MessageCompleted(int hop, String kind, String finishReason, String traceJson)
            implements ChatEvent {
    }

    /**
     * token 级增量（打字机）：deltaKind = "reasoning"（思考）| "content"（正文）。
     * 只在流式渠道产生；高频事件，前端直接追加渲染。
     */
    record MessageDelta(int hop, String deltaKind, String text) implements ChatEvent {
    }

    /** 开始执行某个点单（并行多单时逐个发）。 */
    record ToolCallStarted(int hop, String toolCallId, String toolName, String argumentsJson)
            implements ChatEvent {
    }

    /** 点单执行完毕（失败也是完成——失败原因就是结果，模型看得见才能自纠）。 */
    record ToolCallCompleted(int hop, String toolName, boolean failed,
                             String resultPreview, String executionJson)
            implements ChatEvent {
    }

    /** 达到工具循环预算：剩余点单不再执行（回填上限提示）。 */
    record BudgetExceeded(int hop, int maxRounds) implements ChatEvent {
    }

    /** 最终回复已入树（正文节点落库完成）。 */
    record AssistantSaved(String nodeId) implements ChatEvent {
    }

    /** 整轮完成：result 内含 timeline 全量（此时 timeline 收集器已闭合）。 */
    record AgentCompleted(ChatAppService.AskResult result) implements ChatEvent {
    }

    /** 整轮失败（渠道 404 / LLM 异常等）：SSE 端点捕获异常后补发。 */
    record AgentFailed(String message) implements ChatEvent {
    }
}
