package com.cardinal.agent.chat.domain.model.valueobj;

/**
 * 值对象：一次提问的执行策略——工具循环预算 + 上下文窗口。
 *
 * 【为什么存在】防模型无限点单（循环必须有出口）：模型不再点单 = 自然结束；
 * 达到上限 = 强制停止。投影窗口（保留多少条上下文）与循环预算同属"一次提问的约束"，
 * 收在同一个值对象里才有"一次提问一份策略"的形状。
 */
public record LoopPolicy(int maxToolRounds, int maxContextMessages) {

    /** 默认工具循环预算（原值迁移，行为不变）。 */
    public static final int DEFAULT_MAX_TOOL_ROUNDS = 5;

    /** 默认上下文窗口（条数）：20 条 ≈ 10 轮问答（原值迁移，行为不变）。 */
    public static final int DEFAULT_MAX_CONTEXT_MESSAGES = 20;

    public static LoopPolicy defaults() {
        return new LoopPolicy(DEFAULT_MAX_TOOL_ROUNDS, DEFAULT_MAX_CONTEXT_MESSAGES);
    }

    public LoopPolicy {
        if (maxToolRounds < 1) {
            throw new IllegalArgumentException("maxToolRounds 至少为 1，收到: " + maxToolRounds);
        }
        if (maxContextMessages < 1) {
            throw new IllegalArgumentException("maxContextMessages 至少为 1，收到: " + maxContextMessages);
        }
    }
}
