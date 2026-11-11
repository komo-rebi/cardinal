package com.study.agent.chat.domain.model;

/**
 * 值对象：Turn 轮次预算与上下文投影约束（TurnPolicy）——一次提问允许的执行约束。
 *
 * 【为什么存在】防模型无限点单（4-1 的循环预算）。此前 maxRounds=5 是 doAsk 里的
 * 内联魔法数字：规则硬编码在流程里，想调整（如深度调研模式放宽轮次）就得改代码。
 * 领域化为值对象后：约束有了名字，未来可从请求/配置/agent 预设解析出不同策略。
 *
 * 【maxMessages 为什么也在这里】滑动窗口上限（原 ChatAppService.HISTORY_MAX_MESSAGES=20）
 * 是投影函数 SessionTree.projectToMessages 的策略入参——"保留多少条上下文"与
 * "允许几轮工具"同属一轮提问的执行约束，收在同一个值对象里才有"一次提问一份策略"的形状。
 *
 * 【为什么是值对象】不可变、属性全等即等价、无独立身份——两个 defaults() 互换没有任何区别。
 */
public record TurnPolicy(int maxRounds, int maxMessages) {

    /** 默认工具轮次预算：内联时代的值原样提升（行为不变）。 */
    public static final int DEFAULT_MAX_ROUNDS = 5;

    /** 默认上下文窗口（条数）：20 条 ≈ 10 轮问答，原 HISTORY_MAX_MESSAGES 的值原样迁入（行为不变）。 */
    public static final int DEFAULT_MAX_MESSAGES = 20;

    public static TurnPolicy defaults() {
        return new TurnPolicy(DEFAULT_MAX_ROUNDS, DEFAULT_MAX_MESSAGES);
    }

    public TurnPolicy {
        if (maxRounds < 1) {
            throw new IllegalArgumentException("maxRounds 至少为 1，收到: " + maxRounds);
        }
        if (maxMessages < 1) {
            throw new IllegalArgumentException("maxMessages 至少为 1，收到: " + maxMessages);
        }
    }
}
