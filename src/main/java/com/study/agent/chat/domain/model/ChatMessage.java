package com.study.agent.chat.domain.model;

/**
 * 领域值对象：一条聊天消息（role + content）。
 * 对应 design.md 中 ChatMessage 契约；role 的线上传输名与 OpenAI 兼容协议一致（小写）。
 *
 * 里程碑进度：目标 1「单轮对话」——本类只承载 system/user/assistant 文本消息；
 * assistant 的 tool_calls、role=tool 的结果消息在目标 3「工具调用」时扩展。
 */
public record ChatMessage(Role role, String content) {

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
}
