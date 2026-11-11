package com.study.agent.chat.domain.model;

import java.time.LocalDateTime;
import java.util.List;

/**
 * 领域实体：会话树上的一个条目（SessionEntry）——"已经发生的既成事实"的最小单元。
 *
 * 【为什么存在】上一单把树坐标（entry_id/parent_id/entry_type）散在 Port 与 adapter 里，
 * "上下文是什么"要跨三个文件拼凑才能读懂。本类把它升格为一等领域概念：
 * 树的每个节点可寻址（entryId）、有类别（Type）、挂在父节点下（parentId）。
 *
 * 【两层分类的合并】存储层是 (entry_type, role) 两列：entry_type ∈ {message, event}，
 * role ∈ {user, assistant, tool, event}。本类合并为一个语义枚举 {@link Type}
 * （USER/ASSISTANT/TOOL_CALL/TOOL_RESULT/EVENT），与存储值双向对齐（storageType/storageRole/fromStorage）——
 * 存储列值不变（旧数据零迁移），领域里不再出现裸字符串分类。
 *
 * 【读写两个形状】
 * - 本体（读）：payload 是已解析的领域结构（{@link Payload}），投影不依赖 JSON——领域层不得引入 Jackson。
 * - {@link Draft}（写）：paramsJson 是序列化后的原始列值，由应用层（持 Jackson）序列化好；
 *   读写不对称是刻意的：投影只关心 toolCalls/toolCallId 两种已知形状，其余形状在读取侧归入无载荷。
 */
public record SessionEntry(String entryId, String parentId, Type entryType, String content,
                           Payload payload, LocalDateTime at) {

    /**
     * 条目类别枚举：对齐存储 entry_type/role 两列的值（对齐关系见各常量的 storage 映射）。
     * 未来类型（compaction 压缩 / context_edit 修正）加枚举值即可，投影处显式分支。
     */
    public enum Type {
        /** 用户消息（entry_type=message, role=user）。 */
        USER("message", "user"),
        /** assistant 终稿正文（entry_type=message, role=assistant，无点单）。 */
        ASSISTANT("message", "assistant"),
        /** assistant 工具点单存根（entry_type=message, role=assistant，payload 带全部 toolCalls）。 */
        TOOL_CALL("message", "assistant"),
        /** 工具执行结果回填（entry_type=message, role=tool）。 */
        TOOL_RESULT("message", "tool"),
        /** 操作留痕事件（entry_type=event, role=event），占树上位置但不进模型投影。 */
        EVENT("event", "event");

        private final String storageType;
        private final String storageRole;

        Type(String storageType, String storageRole) {
            this.storageType = storageType;
            this.storageRole = storageRole;
        }

        /** 对齐存储 entry_type 列的值（不可改名：已有数据依赖）。 */
        public String storageType() {
            return storageType;
        }

        /** 对齐存储 role 列的值（不可改名：已有数据依赖）。 */
        public String storageRole() {
            return storageRole;
        }

        /**
         * 从存储两列还原枚举。ASSISTANT 与 TOOL_CALL 在存储上是同一对列值（message+assistant），
         * 区分靠 payload（有点单 = TOOL_CALL）——故还原必须带 payload。
         * 未知组合直接报错：存储协议变更要显式感知，不许静默吞。
         */
        public static Type fromStorage(String storageType, String storageRole, Payload payload) {
            for (Type t : values()) {
                if (t.storageType.equals(storageType) && t.storageRole.equals(storageRole)) {
                    // message+assistant 的歧义对：有点单载荷才是 TOOL_CALL
                    if (t == ASSISTANT && payload != null && payload.hasToolCalls()) {
                        return TOOL_CALL;
                    }
                    return t;
                }
            }
            throw new IllegalArgumentException("未知条目类型: entry_type=" + storageType + ", role=" + storageRole);
        }
    }

    /**
     * 条目载荷（读侧领域结构）：投影所需的结构化协议数据，由持久化 adapter 从 params_json 解析而来。
     * 只建模投影关心的两种已知形状（点单 / 结果挂接）；事件载荷等投影不消费的形状归入 absent。
     */
    public record Payload(List<ToolCall> toolCalls, String toolCallId) {

        public Payload {
            toolCalls = toolCalls == null ? null : List.copyOf(toolCalls);
        }

        /** 无载荷：普通消息（user/assistant 正文/event），投影按 content 走。 */
        public static Payload absent() {
            return new Payload(null, null);
        }

        /** 点单存根载荷：一行携带本轮全部工具调用。 */
        public static Payload ofToolCalls(List<ToolCall> calls) {
            return new Payload(calls, null);
        }

        /** 结果挂接载荷：toolCallId 指向被回填的调用。 */
        public static Payload ofToolCallId(String callId) {
            return new Payload(null, callId);
        }

        /** 是否携带点单（非空列表才作数，空列表与脏数据同视）。 */
        public boolean hasToolCalls() {
            return toolCalls != null && !toolCalls.isEmpty();
        }
    }

    /**
     * 一次入库动作的完整列（写侧值对象）。entryId 由 {@link SessionTree#append} 生成后经
     * {@link #withEntryId} 回填（领域树是 id 的真源，存储只是照抄）；统计字段只有 assistant 终稿行使用。
     * 用 {@link #simple} 构造普通条目，assistant 终稿用 {@link #fromAssistant}。
     */
    public record Draft(
            String entryId,
            String sessionId,
            Type entryType,
            String content,
            String paramsJson,
            String parentId,
            String reasoning,
            String requestedModel,
            String servedModel,
            Integer promptTokens,
            Integer completionTokens,
            Integer totalTokens,
            Integer reasoningTokens,
            String finishReason,
            Integer elapsedMillis,
            String traceJson
    ) {
        /** 普通条目（user/存根/结果/event）：核心五元组 + sessionId，entryId 留空待树生成。 */
        public static Draft simple(Type entryType, String sessionId, String content,
                                   String paramsJson, String parentId) {
            return new Draft(null, sessionId, entryType, content, paramsJson, parentId,
                    null, null, null, null, null, null, null, null, null, null);
        }

        /** assistant 终稿行：复用 AssistantTurn 的全部统计字段（该 record 归 Port 契约所有）。 */
        public static Draft fromAssistant(String sessionId,
                                          com.study.agent.chat.domain.port.ChatSessionRepository.AssistantTurn turn,
                                          String parentEntryId) {
            return new Draft(null, sessionId, Type.ASSISTANT, turn.content(), turn.paramsJson(), parentEntryId,
                    turn.reasoning(), turn.requestedModel(), turn.servedModel(),
                    turn.promptTokens(), turn.completionTokens(), turn.totalTokens(), turn.reasoningTokens(),
                    turn.finishReason(), turn.elapsedMillis(), turn.traceJson());
        }

        /** 树分配了 entryId 后回填（record 不可变，重建副本）。 */
        public Draft withEntryId(String newEntryId) {
            return new Draft(newEntryId, sessionId, entryType, content, paramsJson, parentId,
                    reasoning, requestedModel, servedModel,
                    promptTokens, completionTokens, totalTokens, reasoningTokens,
                    finishReason, elapsedMillis, traceJson);
        }
    }
}
