package com.cardinal.agent.chat.application;

import com.cardinal.agent.chat.domain.model.valueobj.TimelineEntry;

import java.util.ArrayList;
import java.util.List;
import java.util.function.Consumer;

/**
 * timeline 收集器：ChatEvent 流 → TimelineEntry 列表的订阅者。
 *
 * 【存在意义】事件化的实证——timeline 不再由循环手工拼装（原 timeline.add 散布循环内），
 * 而是事件的订阅产物。循环发出什么事件，timeline 就长什么样；将来 SSE/审计/审批门
 * 是并列的其他订阅者，互不干扰。条目结构与事件化前逐字一致（前端零改动）。
 */
public final class TimelineCollector implements Consumer<ChatEvent> {

    private final List<TimelineEntry> timeline = new ArrayList<>();

    @Override
    public void accept(ChatEvent event) {
        if (event instanceof ChatEvent.AskStarted e) {
            timeline.add(TimelineEntry.now("user_in", "用户提问入库", TimelineEntry.DB,
                    "chat_message 表（user 行）", null));
        } else if (event instanceof ChatEvent.MessageCompleted e) {
            timeline.add(TimelineEntry.nowAt("llm_call_" + e.hop(), "user_in", "llm_call",
                    "模型调用 #" + e.hop(), TimelineEntry.MEMORY,
                    "随响应返回前端 + 应用日志（请求原文在 trace_json 列）", e.traceJson()));
        } else if (event instanceof ChatEvent.ToolCallCompleted e) {
            timeline.add(TimelineEntry.nowAt("tool_exec_" + e.hop(), "llm_call_" + e.hop(), "tool_exec",
                    "工具执行 " + e.toolName(), TimelineEntry.DB,
                    "chat_message 表（点单行 + 结果行，各一条）", e.executionJson()));
        } else if (event instanceof ChatEvent.AssistantSaved) {
            timeline.add(TimelineEntry.now("assistant_saved", "AI 回复入库", TimelineEntry.DB,
                    "chat_message 表（assistant 行：正文 + 计费）", null));
        }
        // BudgetExceeded / AgentCompleted / AgentFailed 不产生条目（与事件化前的 timeline 一致）
    }

    /** 收集结果（AgentCompleted 前调用：此时 assistant_saved 已入列）。 */
    public List<TimelineEntry> timeline() {
        return List.copyOf(timeline);
    }
}
