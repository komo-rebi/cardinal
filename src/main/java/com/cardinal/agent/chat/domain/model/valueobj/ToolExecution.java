package com.cardinal.agent.chat.domain.model.valueobj;

/**
 * 领域值对象：一次工具执行的完整记录（模型点单 → 执行结果）。
 *
 * 为什么三个字段都要：验证"模型真的调用了工具"需要字面证据链——
 * argumentsJson 是模型生成的点单原文（不是我们拼的），result 是我们执行后回填的原文。
 * 两者都以 role=tool 协议往返，这里是对前端气泡渲染的透出。
 *
 * @param toolName      工具名
 * @param argumentsJson 模型产出的参数 JSON 原文
 * @param result        执行结果原文（含失败原因；将以 role=tool 回填）
 */
public record ToolExecution(String toolName, String argumentsJson, String result) {
}
