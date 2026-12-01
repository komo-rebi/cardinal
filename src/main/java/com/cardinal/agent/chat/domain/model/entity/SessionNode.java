package com.cardinal.agent.chat.domain.model.entity;

import java.time.LocalDateTime;

import com.cardinal.agent.chat.domain.model.valueobj.LlmResponse;
import com.cardinal.agent.chat.domain.model.valueobj.ToolCall;
import com.cardinal.agent.chat.domain.model.valueobj.Usage;

/**
 * 实体（sealed 三类）：会话树上的一个节点——"已经发生的既成事实"的最小单元。
 *
 * 【心智模型】会话里发生的一切，树上都有一条可寻址的记录，只有三种：
 *   用户输入 → 模型调用（说话或点单）→ 工具结果 → 模型调用（说话）→ …
 * 节点用 parentId 链成树（链式挂接，无独立"轮次"实体——一轮 = 树上从用户输入到叶子的路径）。
 *
 * 【三类节点各自的载荷】不是所有节点塞一坨字段，而是每种节点带自己的东西：
 *   UserInput  → 文本
 *   LlmCall    → 模型返回（两类之一）+ 计费（只有它花钱）+ 请求原文留痕（traceJson）
 *   ToolResult → 挂接的调用 id + 结果文本（成功值或失败原因——失败也是结果，回传给模型自纠）
 *
 * 【与存储列的映射】adapter 负责双向映射到 chat_message 表（entry_id/parent_id/role/params_json），
 * 本接口不感知存储——领域层不出现 JSON/SQL。
 */
public sealed interface SessionNode permits SessionNode.UserInput, SessionNode.LlmCall, SessionNode.ToolResult {

    /** 节点身份：8-hex 随机 id，树上可寻址（前端时间线高亮、分支回放都用它定位）。 */
    String nodeId();

    /** 挂接点：父节点 id；null = 树根（本会话第一条用户输入）。 */
    String parentId();

    /** 发生时间。 */
    LocalDateTime at();

    /**
     * 节点一：用户输入。树的起点（每轮提问的第一条）。
     */
    record UserInput(String nodeId, String parentId, String text, LocalDateTime at) implements SessionNode {
    }

    /**
     * 节点二：一次大模型调用（请求 + 返回 + 计费，一次调用一条记录、单独计费一次）。
     *
     * @param response 模型返回：TextAnswer（说话，本轮结束）或 ToolCallRequest（点单，去执行工具）
     * @param usage    计费账目；旧数据/缺失时为 null（不影响投影）
     * @param traceJson 请求/响应协议原文（请求留痕走这里，不重复存请求对象）
     */
    record LlmCall(String nodeId, String parentId, LlmResponse response, Usage usage,
                   String traceJson, LocalDateTime at) implements SessionNode {
    }

    /**
     * 节点三：一次工具执行的回填（有工具调用就有工具结果；失败原因也作为结果回传，让模型自己决定下一步）。
     *
     * @param toolCallId   对应 {@link ToolCall#id()}——协议要求结果靠它挂到点单下面
     * @param toolName     被调用的工具名（展示用；旧数据无此信息，为 null）
     * @param argumentsJson 模型点单时的参数原文（展示用；旧数据为 null）
     * @param result       结果文本（失败时是失败原因——对模型来说都是"结果"）
     * @param failed       是否执行失败（展示/统计用；投影不区分——失败也回传）
     */
    record ToolResult(String nodeId, String parentId, String toolCallId, String toolName,
                      String argumentsJson, String result, boolean failed, LocalDateTime at) implements SessionNode {
    }
}
