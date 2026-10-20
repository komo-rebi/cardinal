package com.study.agent.chat.domain.port;

import java.util.List;

/**
 * Port：会话与消息的持久化仓储（仓储模式：接口在领域层，实现在外层适配器）。
 *
 * 换存储技术（PostgreSQL → H2 → 内存）只换 adapter/persistence 下的实现类，
 * 应用层与接口层零改动——这是依赖倒置在这个项目里最直接的收益。
 *
 * 数据形状（嵌套 record）刻意定义在接口里：仓储的入参/出参属于"契约的一部分"，
 * 与实现共用同一套类型，避免实现层与领域层各造一套再互相转换。
 */
public interface ChatSessionRepository {

    /** 新建会话；标题取首句前 30 字。返回会话 id（UUID）。 */
    String createSession(String firstQuestion);

    /** 追加用户消息（paramsSnapshot 为本轮参数快照，序列化后落库）。 */
    void appendUserMessage(String sessionId, String content, Object paramsSnapshot);

    /** 追加 AI 回复消息（带统计与 trace 原文）。 */
    void appendAssistantMessage(String sessionId, AssistantTurn turn);

    /** 会话列表（含已归档，前端分组渲染）：按最近更新排序。 */
    List<SessionView> listSessions();

    /** 归档会话（软删除：数据保留，列表隐藏）。返回是否命中（false = 会话不存在）。 */
    boolean archiveSession(String sessionId);

    /** 恢复归档会话。返回是否命中。 */
    boolean restoreSession(String sessionId);

    /** 会话详情：会话信息 + 全部消息（按时间正序）。会话不存在返回 null。 */
    SessionDetail getSession(String sessionId);

    /** AI 回复入库的入参（由应用服务组装，仓储不依赖领域服务类型）。 */
    record AssistantTurn(
            String content,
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
    }

    /** 会话列表行。archived=true 表示已归档（软删除），列表界面隐藏但数据仍在。 */
    record SessionView(String id, String title, java.time.LocalDateTime updatedAt, int messageCount, boolean archived) {
    }

    /** 消息行。user 行只有 content/paramsJson；assistant 行带统计与 trace。 */
    record MessageRow(
            long id,
            String role,
            String content,
            String paramsJson,
            String reasoning,
            String requestedModel,
            String servedModel,
            Integer promptTokens,
            Integer completionTokens,
            Integer totalTokens,
            Integer reasoningTokens,
            String finishReason,
            Integer elapsedMillis,
            String traceJson,
            java.time.LocalDateTime createdAt
    ) {
    }

    /** 会话详情：头部 + 消息。 */
    record SessionDetail(SessionView session, List<MessageRow> messages) {
    }
}
