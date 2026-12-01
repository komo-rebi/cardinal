package com.cardinal.agent.chat.domain.port;

import com.cardinal.agent.chat.domain.model.entity.ToolDefinition;

/**
 * Port：模型可调用的工具（学习计划 3-1）。
 *
 * 关键认知：模型只是"请求"调用工具（点单），真正的执行权永远在我们手里——
 * 本接口就是"执行权"的抽象：领域层向它要结果，不关心结果怎么算出来的。
 *
 * 实现方职责：
 * - definition() 提供发给模型的功能说明书（JSON Schema）
 * - execute() 真正干活；入参是模型产出的参数 JSON 原文，实现层自行解析（Jackson 只许在实现层用）
 *
 * 失败语义：实现层不抛异常，把失败原因作为字符串返回（如"表达式无法解析: ..."）——
 * 结果会以 role=tool 回填给模型，让它看到失败原因（3-2 系统化失败自纠；抛异常反而丢失学习观察点）。
 */
public interface Tool {

    /** 发给模型的功能说明书。 */
    ToolDefinition definition();

    /**
     * 执行工具。
     *
     * @param argumentsJson 模型产出的参数 JSON 原文（可能不合法，实现层自行校验）
     * @return 结果文本（含失败原因），将以 role=tool 消息回填给模型
     */
    String execute(String argumentsJson);
}
