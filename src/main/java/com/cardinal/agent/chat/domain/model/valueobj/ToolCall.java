package com.cardinal.agent.chat.domain.model.valueobj;

/**
 * 领域值对象：模型请求调用的一次工具（协议里的 tool_calls 数组元素）。
 *
 * 学习计划 3-1。关键认知：argumentsJson 是模型"预测"出来的 JSON 字符串，不是我们拼的——
 * 它可能不合法（3-2 讲校验与失败回填）；id 用于把回填的 role=tool 结果与调用一一对应。
 *
 * @param id            协议生成的调用 id（如 call_abc123），回填 role=tool 时必须带上
 * @param name          模型想调用的工具名（对应 ToolDefinition.name）
 * @param argumentsJson 参数 JSON 原文（不解析、不加工，执行方自行读取——领域层不碰 Jackson）
 */
public record ToolCall(String id, String name, String argumentsJson) {
}
