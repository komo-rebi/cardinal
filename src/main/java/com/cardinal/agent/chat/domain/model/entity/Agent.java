package com.cardinal.agent.chat.domain.model.entity;

import java.util.List;

/**
 * 聚合根：agent（人设 + 工具白名单）——会话创建时绑定并定型。
 *
 * 【心智模型】agent 是"这个助手是谁、会用什么工具"：
 * - name / systemPrompt：人设（谁在说话、按什么风格说话）
 * - toolIds：工具白名单（工具定义的 name 即身份）——会话发起模型调用时，只有白名单内的工具会写进请求
 * - builtin：内置 default 不可删除
 *
 * 【不可变聚合】单机配置/模板驱动的聚合天然不可变：改人设 = 换一个新的 Agent record 落库
 * （与 {@link LlmChannel} 同一哲学）。跨聚合引用一律存 id：会话只存 agentId 字符串。
 *
 * 【白名单语义】toolIds 为空 = 不设限，全部启用工具对模型可见（最常见的默认）；
 * 非空 = 只开放列出的工具。判定见 {@link #allowsTool}。
 *
 * @param toolIds 工具白名单（元素 = ToolDefinition.name；空列表 = 全部放行）
 */
public record Agent(String id, String name, String systemPrompt, List<String> toolIds, boolean builtin) {

    public Agent {
        toolIds = toolIds == null ? List.of() : List.copyOf(toolIds);
        if (name == null || name.isBlank()) {
            throw new IllegalArgumentException("agent name 不能为空");
        }
        if (systemPrompt == null || systemPrompt.isBlank()) {
            throw new IllegalArgumentException("agent systemPrompt 不能为空");
        }
    }

    /** 工具白名单判定：空 = 全部放行；非空 = 只放行列出的。 */
    public boolean allowsTool(String toolName) {
        return toolIds.isEmpty() || toolIds.contains(toolName);
    }

    /** 内置默认 agent（启动 seed / 兜底用）：人设真值在库里，这里是代码侧的形状兜底。 */
    public static Agent builtinDefault(String id, String name, String systemPrompt) {
        return new Agent(id, name, systemPrompt, List.of(), true);
    }
}
