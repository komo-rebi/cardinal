package com.study.agent.chat.domain.model;

import java.util.ArrayList;
import java.util.List;

/**
 * 领域对象：一轮提问（Turn）的工作状态——append-only 消息日志 + 生命周期。
 *
 * 【为什么存在】LLM 协议无状态：每次请求独立携带完整 messages 数组，跳与跳之间
 * 靠"整体重发"传递记忆。为了系统可理解、可随时回答"这次到底传了什么"，
 * 调用方在应用层显式维护状态：本对象就是那次提问的工作日志（学习计划 4-1 前置结构重构）。
 *
 * 三层状态（按生命周期）：
 *   Conversation（会话态，跨提问，chat_message 表持久）
 *     ⊃ Turn（轮次态，单次提问，本对象——内存工作日志）
 *       ⊃ Hop（跳次快照，单次调用，snapshot() 发出的数组，由 LlmCallTrace/timeline 记录）
 *
 * 不变量：
 *   1. log 只追加不修改（append-only）：第 N 跳请求 = 前 N-1 跳全部内容 + 新追加的存根与回填
 *   2. snapshot() 返回不可变视图：调用方改不动已发生的历史
 */
public class Turn {

    /** 轮次生命周期：收到提问 → 调用模型 → 执行工具（可与 CALLING 交替循环）→ 本轮有答案。 */
    public enum Status { RECEIVED, CALLING, TOOL_EXECUTING, ANSWERED }

    private final List<ChatMessage> log = new ArrayList<>();
    private Status status;

    private Turn() { }

    /** 开启一轮：system(每轮现拼，不入库) + 历史(之前轮次) + 本轮 user。 */
    public static Turn begin(String systemPrompt, List<ChatMessage> history, String userInput) {
        Turn turn = new Turn();
        turn.log.add(ChatMessage.system(systemPrompt));
        turn.log.addAll(history);
        turn.log.add(ChatMessage.user(userInput));
        turn.status = Status.RECEIVED;
        return turn;
    }

    public void markCalling()       { this.status = Status.CALLING; }
    public void markToolExecuting() { this.status = Status.TOOL_EXECUTING; }
    public void markAnswered()      { this.status = Status.ANSWERED; }

    /** 点单存根原样入日志（协议要求：tool 结果靠 tool_call_id 挂它下面）。 */
    public void appendStub(List<ToolCall> toolCalls) {
        log.add(ChatMessage.assistantToolCalls(toolCalls));
    }

    /** 回填一条工具结果（与点单一一配对）。 */
    public void appendResult(String toolCallId, String result) {
        log.add(ChatMessage.toolResult(toolCallId, result));
    }

    /** 当前日志的不可变快照——每次发给模型的完整 messages 数组。 */
    public List<ChatMessage> snapshot() {
        return List.copyOf(log);
    }

    public Status status() {
        return status;
    }

    /** 日志当前长度（含 system）。 */
    public int size() {
        return log.size();
    }
}
