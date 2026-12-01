package com.cardinal.agent.chat.domain.model.entity;

/**
 * 领域值对象：工具的功能说明书（协议里 tools 数组元素的 function 部分）。
 *
 * 学习计划 3-1。这份说明书随请求发给模型，模型据此决定"要不要调、传什么参数"——
 * description 写得好坏直接影响模型会不会用、用得对不对（它是模型的"工具使用说明书"）。
 *
 * @param name           工具名（模型点单时引用它；命名要见名知意）
 * @param description    干什么用、什么时候该用（模型的决策依据）
 * @param parametersJson 参数的 JSON Schema 原文（不透明文本：领域层不依赖 Jackson，
 *                       序列化进请求由 adapter 层解析嵌入）
 */
public record ToolDefinition(String name, String description, String parametersJson) {
}
