package com.study.agent.store;

import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.annotation.PostConstruct;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.stereotype.Component;

import java.time.LocalDateTime;
import java.util.List;
import java.util.UUID;

/**
 * 会话持久化存储（PostgreSQL，JdbcTemplate 直写 SQL）。
 *
 * 【设计决策】
 * - 为什么 JDBC 不用 JPA：学习期要看见每条 SQL 在干什么（同 ADR-0006 的理念）
 * - 问答存成两条消息（role=user / assistant）而不是一条问答对：
 *   下一课做内存多轮时，历史就是 messages 数组，零改动衔接
 * - 常用统计字段（tokens/finish/model/耗时）独立成列方便查询统计；
 *   大 JSON（参数快照 / trace 原文）整块存 TEXT，不解析不索引
 * - 表结构用 CREATE TABLE IF NOT EXISTS 自动建：学习项目不引 Flyway，避免迁移工具的学习成本
 *
 * 【本次目标】聊天记录落库 + 历史会话可查（用户需求：刷新不丢、能看历史）
 * 【完成标准】POST /api/chat 落库；GET /api/sessions 列表；GET /api/sessions/{id} 详情；重启后仍在
 */
@Component
public class ChatSessionStore {

    private static final Logger log = LoggerFactory.getLogger(ChatSessionStore.class);

    private static final String ROLE_USER = "user";
    private static final String ROLE_ASSISTANT = "assistant";

    private final JdbcTemplate jdbc;
    private final ObjectMapper mapper;

    public ChatSessionStore(JdbcTemplate jdbc, ObjectMapper mapper) {
        this.jdbc = jdbc;
        this.mapper = mapper;
    }

    /** 启动时自动建表：幂等，已存在则跳过。 */
    @PostConstruct
    void initSchema() {
        jdbc.execute("""
                CREATE TABLE IF NOT EXISTS chat_session (
                    id         VARCHAR(36)  PRIMARY KEY,
                    title      VARCHAR(120) NOT NULL,
                    created_at TIMESTAMP    NOT NULL,
                    updated_at TIMESTAMP    NOT NULL
                )""");
        jdbc.execute("""
                CREATE TABLE IF NOT EXISTS chat_message (
                    id                BIGSERIAL    PRIMARY KEY,
                    session_id        VARCHAR(36)  NOT NULL,
                    role              VARCHAR(16)  NOT NULL,
                    content           TEXT         NOT NULL,
                    params_json       TEXT,
                    reasoning         TEXT,
                    requested_model   VARCHAR(64),
                    served_model      VARCHAR(64),
                    prompt_tokens     INTEGER,
                    completion_tokens INTEGER,
                    total_tokens      INTEGER,
                    reasoning_tokens  INTEGER,
                    finish_reason     VARCHAR(32),
                    elapsed_millis    INTEGER,
                    trace_json        TEXT,
                    created_at        TIMESTAMP    NOT NULL
                )""");
        jdbc.execute("CREATE INDEX IF NOT EXISTS idx_msg_session ON chat_message (session_id, id)");
        log.info("[store] 会话表就绪（chat_session / chat_message）");
    }

    /** 新建会话；标题取首句前 30 字。返回会话 id。 */
    public String createSession(String firstQuestion) {
        String id = UUID.randomUUID().toString();
        String title = truncateTitle(firstQuestion);
        LocalDateTime now = LocalDateTime.now();
        jdbc.update("INSERT INTO chat_session (id, title, created_at, updated_at) VALUES (?,?,?,?)",
                id, title, now, now);
        return id;
    }

    /** 追加用户消息（带本轮参数快照）。 */
    public void appendUserMessage(String sessionId, String content, Object paramsSnapshot) {
        jdbc.update("""
                INSERT INTO chat_message (session_id, role, content, params_json, created_at)
                VALUES (?,?,?,?,?)""",
                sessionId, ROLE_USER, content, toJson(paramsSnapshot), LocalDateTime.now());
        touchSession(sessionId);
    }

    /** 追加 AI 回复消息（带统计与 trace 原文）。 */
    public void appendAssistantMessage(String sessionId, AssistantTurn turn) {
        jdbc.update("""
                INSERT INTO chat_message
                    (session_id, role, content, reasoning, requested_model, served_model,
                     prompt_tokens, completion_tokens, total_tokens, reasoning_tokens,
                     finish_reason, elapsed_millis, trace_json, created_at)
                VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?,?)""",
                sessionId, ROLE_ASSISTANT, turn.content(), turn.reasoning(),
                turn.requestedModel(), turn.servedModel(),
                turn.promptTokens(), turn.completionTokens(), turn.totalTokens(), turn.reasoningTokens(),
                turn.finishReason(), turn.elapsedMillis(), turn.traceJson(), LocalDateTime.now());
        touchSession(sessionId);
    }

    /** 会话列表（侧栏用）：按最近更新排序。 */
    public List<SessionView> listSessions() {
        return jdbc.query("""
                SELECT s.id, s.title, s.updated_at, COUNT(m.id) AS message_count
                FROM chat_session s LEFT JOIN chat_message m ON m.session_id = s.id
                GROUP BY s.id, s.title, s.updated_at
                ORDER BY s.updated_at DESC""",
                (rs, i) -> new SessionView(
                        rs.getString("id"), rs.getString("title"),
                        rs.getTimestamp("updated_at").toLocalDateTime(), rs.getInt("message_count")));
    }

    /** 会话详情：会话信息 + 全部消息（按时间正序）。会话不存在返回 null。 */
    public SessionDetail getSession(String sessionId) {
        List<SessionView> head = jdbc.query(
                "SELECT id, title, updated_at, 0 AS message_count FROM chat_session WHERE id = ?",
                sessionRowMapper(), sessionId);
        if (head.isEmpty()) {
            return null;
        }
        List<MessageRow> messages = jdbc.query("""
                SELECT * FROM chat_message WHERE session_id = ? ORDER BY id""",
                messageRowMapper(), sessionId);
        return new SessionDetail(head.get(0), messages);
    }

    private RowMapper<SessionView> sessionRowMapper() {
        return (rs, i) -> new SessionView(
                rs.getString("id"), rs.getString("title"),
                rs.getTimestamp("updated_at").toLocalDateTime(), rs.getInt("message_count"));
    }

    private RowMapper<MessageRow> messageRowMapper() {
        return (rs, i) -> new MessageRow(
                rs.getLong("id"), rs.getString("role"), rs.getString("content"),
                rs.getString("params_json"), rs.getString("reasoning"),
                rs.getString("requested_model"), rs.getString("served_model"),
                (Integer) rs.getObject("prompt_tokens"), (Integer) rs.getObject("completion_tokens"),
                (Integer) rs.getObject("total_tokens"), (Integer) rs.getObject("reasoning_tokens"),
                rs.getString("finish_reason"), (Integer) rs.getObject("elapsed_millis"),
                rs.getString("trace_json"), rs.getTimestamp("created_at").toLocalDateTime());
    }

    private void touchSession(String sessionId) {
        jdbc.update("UPDATE chat_session SET updated_at = ? WHERE id = ?", LocalDateTime.now(), sessionId);
    }

    private String toJson(Object value) {
        if (value == null) {
            return null;
        }
        try {
            return mapper.writeValueAsString(value);
        } catch (Exception e) {
            // 序列化失败不该挡住保存正文——降级为错误标记
            return "{\"error\":\"serialize failed: " + e.getMessage().replace("\"", "'") + "\"}";
        }
    }

    private static String truncateTitle(String question) {
        String q = question == null ? "" : question.strip();
        return q.length() <= 30 ? q : q.substring(0, 30);
    }

    /** 会话列表行。 */
    public record SessionView(String id, String title, LocalDateTime updatedAt, int messageCount) {
    }

    /** 消息行。user 行只有 content/paramsJson；assistant 行带统计与 trace。 */
    public record MessageRow(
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
            LocalDateTime createdAt
    ) {
    }

    /** 会话详情：头部 + 消息。 */
    public record SessionDetail(SessionView session, List<MessageRow> messages) {
    }

    /** AI 回复入库的入参（由 ChatService 组装，store 不依赖领域类型）。 */
    public record AssistantTurn(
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
}
