package com.cardinal.agent.chat.domain.model.valueobj;

/**
 * 值对象：会话用量汇总（SessionUsage）——Session 聚合的消费账本读模型。
 *
 * 【为什么存在】单条 assistant 行的 TokenUsage 是值对象（一次跳的计量）；把一个
 * 会话的全部计量累计起来，就得到"这个会话花了多少"——审计/成本可见性的最小单元。
 *
 * 【为什么是读模型不是实体】当前由 SQL 实时 SUM 得出（源数据只有一份：
 * chat_message 行），不存在并发累加的账本行。若未来要预算控制（超限熔断）
 * 或跨会话计费，才需要物化为实体（独立累计表 + 行级更新）。
 * 建模练习点：同样的"汇总"，有没有并发写、要不要熔断，决定它是读模型还是实体。
 */
public record SessionUsage(
        int messageCount,
        int userMessages,
        int assistantMessages,
        Integer promptTokens,
        Integer completionTokens,
        Integer totalTokens
) {
}
