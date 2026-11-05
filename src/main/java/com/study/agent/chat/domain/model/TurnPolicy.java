package com.study.agent.chat.domain.model;

/**
 * 值对象：Turn 轮次预算（TurnPolicy）——一次提问允许的执行约束。
 *
 * 【为什么存在】防模型无限点单（4-1 的循环预算）。此前 maxRounds=5 是 doAsk 里的
 * 内联魔法数字：规则硬编码在流程里，想调整（如深度调研模式放宽轮次）就得改代码。
 * 领域化为值对象后：约束有了名字，未来可从请求/配置/agent 预设解析出不同策略。
 *
 * 【为什么是值对象】不可变、属性全等即等价、无独立身份——两个 maxRounds=5 的
 * policy 互换没有任何区别。
 */
public record TurnPolicy(int maxRounds) {

    /** 默认预算：内联时代的值原样提升（行为不变），来源注释保留排查线索。 */
    public static final int DEFAULT_MAX_ROUNDS = 5;

    public static TurnPolicy defaults() {
        return new TurnPolicy(DEFAULT_MAX_ROUNDS);
    }

    public TurnPolicy {
        if (maxRounds < 1) {
            throw new IllegalArgumentException("maxRounds 至少为 1，收到: " + maxRounds);
        }
    }
}
