package com.cardinal.agent.chat.domain.model.valueobj;

import java.util.List;

/**
 * 领域值对象：一条聊天消息。对应 design.md 中 ChatMessage 契约；role 的线上传输名与 OpenAI 兼容协议一致（小写）。
 *
 * 【本次目标】学习计划 3-1 工具调用：扩展 assistant 的 tool_calls 与 role=tool 的结果消息
 * 【完成标准】模型请求调工具时能完整往返：assistant(toolCalls) 发出 → role=tool(toolCallId) 回填
 *
 * 字段说明：
 * - toolCalls：assistant 发起的工具调用（模型点单）；其余角色恒为 null
 * - toolCallId：role=tool 时对应哪个调用 id；其余角色恒为 null
 * - content：普通消息是文本；assistant(toolCalls) 时可为 null（模型不说话只点单）
 */
public record ChatMessage(Role role, String content, List<ToolCall> toolCalls, String toolCallId) {

    /** 紧凑构造器：toolCalls 防御性拷贝。 */
    public ChatMessage {
        toolCalls = toolCalls == null ? null : List.copyOf(toolCalls);
    }

    /** 兼容旧调用的两参构造器（纯文本消息）。 */
    public ChatMessage(Role role, String content) {
        this(role, content, null, null);
    }

    /** 消息角色枚举：消灭魔法字符串，类型安全。 */
    public enum Role {
        SYSTEM, USER, ASSISTANT, TOOL;

        /** 协议线上名（小写）。 */
        public String wire() {
            return name().toLowerCase();
        }

        /** 从协议线上名还原枚举，未知值直接报错（协议变更要显式感知）。 */
        public static Role fromWire(String wire) {
            return switch (wire) {
                case "system" -> SYSTEM;
                case "user" -> USER;
                case "assistant" -> ASSISTANT;
                case "tool" -> TOOL;
                default -> throw new IllegalArgumentException("未知消息角色: " + wire);
            };
        }
    }

    public static ChatMessage system(String content) {
        return new ChatMessage(Role.SYSTEM, content);
    }

    public static ChatMessage user(String content) {
        return new ChatMessage(Role.USER, content);
    }

    public static ChatMessage assistant(String content) {
        return new ChatMessage(Role.ASSISTANT, content);
    }

    /** assistant 发起工具调用：模型不说话只点单（content 协议上为 null）。 */
    public static ChatMessage assistantToolCalls(List<ToolCall> toolCalls) {
        return new ChatMessage(Role.ASSISTANT, null, toolCalls, null);
    }

    /** role=tool 的结果回填：toolCallId 与被回填的调用一一对应。 */
    public static ChatMessage toolResult(String toolCallId, String content) {
        return new ChatMessage(Role.TOOL, content, null, toolCallId);
    }
}
