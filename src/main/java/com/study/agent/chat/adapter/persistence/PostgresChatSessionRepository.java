package com.study.agent.chat.adapter.persistence;

import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.annotation.PostConstruct;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.stereotype.Component;

import com.study.agent.chat.domain.port.ChatSessionRepository;
import com.study.agent.chat.domain.port.ChatSessionRepository.AssistantTurn;
import com.study.agent.chat.domain.port.ChatSessionRepository.HistoryMessage;
import com.study.agent.chat.domain.port.ChatSessionRepository.MessageRow;

import static com.study.agent.chat.domain.port.ChatSessionRepository.DEFAULT_AGENT_ID;
import static com.study.agent.chat.domain.port.ChatSessionRepository.DEFAULT_AGENT_NAME;
import static com.study.agent.chat.domain.port.ChatSessionRepository.DEFAULT_SYSTEM_PROMPT;
import com.study.agent.chat.domain.port.ChatSessionRepository.SessionDetail;
import com.study.agent.chat.domain.port.ChatSessionRepository.SessionView;
import java.time.LocalDateTime;
import java.util.List;
import java.util.UUID;

/**
 * 仓储适配器：ChatSessionRepository Port 的 PostgreSQL 实现（chat 上下文 · 基础设施层）。
 *
 * 【设计决策】
 * - 为什么 JDBC 不用 JPA：学习期要看见每条 SQL 在干什么（同 ADR-0006 的理念）
 * - 问答存成两条消息（role=user / assistant）而不是一条问答对：
 *   下一课做内存多轮时，历史就是 messages 数组，零改动衔接
 * - 常用统计字段（tokens/finish/model/耗时）独立成列方便查询统计；
 *   大 JSON（参数快照 / trace 原文）整块存 TEXT，不解析不索引
 * - 表结构用 CREATE TABLE IF NOT EXISTS 自动建：学习项目不引 Flyway，避免迁移工具的学习成本
 *
 */
@Component
public class PostgresChatSessionRepository implements ChatSessionRepository {

    private static final Logger log = LoggerFactory.getLogger(PostgresChatSessionRepository.class);

    private static final String ROLE_USER = "user";
    private static final String ROLE_ASSISTANT = "assistant";
    private static final String ROLE_EVENT = "event";

    private final JdbcTemplate jdbc;
    private final ObjectMapper mapper;

    public PostgresChatSessionRepository(JdbcTemplate jdbc, ObjectMapper mapper) {
        this.jdbc = jdbc;
        this.mapper = mapper;
    }

    /** 启动时自动建表：幂等，已存在则跳过。 */
    @PostConstruct
    void initSchema() {
        // agent 实体表：会话绑定的"人设模板"（未来 model/tools 等配置也挂这里）
        jdbc.execute("""
                CREATE TABLE IF NOT EXISTS agent (
                    id            VARCHAR(36) PRIMARY KEY,
                    name          VARCHAR(64)  NOT NULL,
                    system_prompt TEXT         NOT NULL,
                    created_at    TIMESTAMP    NOT NULL
                )""");
        // 内置默认 agent：ON CONFLICT 幂等 seed；已存在则不覆盖（用户改过的人设不丢）
        jdbc.update("""
                INSERT INTO agent (id, name, system_prompt, created_at)
                VALUES (?, ?, ?, ?)
                ON CONFLICT (id) DO NOTHING""",
                DEFAULT_AGENT_ID, DEFAULT_AGENT_NAME, DEFAULT_SYSTEM_PROMPT, LocalDateTime.now());
        jdbc.execute("""
                CREATE TABLE IF NOT EXISTS chat_session (
                    id         VARCHAR(36)  PRIMARY KEY,
                    title      VARCHAR(120) NOT NULL,
                    archived   BOOLEAN      NOT NULL DEFAULT FALSE,
                    created_at TIMESTAMP    NOT NULL,
                    updated_at TIMESTAMP    NOT NULL
                )""");
        // 旧表补列：ADD COLUMN IF NOT EXISTS 幂等，新表刚建过列则跳过（不引 Flyway 的最小迁移）
        jdbc.execute("ALTER TABLE chat_session ADD COLUMN IF NOT EXISTS archived BOOLEAN NOT NULL DEFAULT FALSE");
        // agent 绑定 + 会话级人设覆盖（旧数据自动得 default，历史会话行为不变）
        jdbc.execute("ALTER TABLE chat_session ADD COLUMN IF NOT EXISTS agent_id VARCHAR(36) NOT NULL DEFAULT '" + DEFAULT_AGENT_ID + "'");
        jdbc.execute("ALTER TABLE chat_session ADD COLUMN IF NOT EXISTS system_prompt TEXT");
        // 多用户归属（User 聚合落地）：旧数据全部归 u_local 本机用户，行为不变
        jdbc.execute("ALTER TABLE chat_session ADD COLUMN IF NOT EXISTS user_id VARCHAR(64) NOT NULL DEFAULT '" + com.study.agent.chat.domain.model.User.LOCAL_ID + "'");
        jdbc.execute("CREATE INDEX IF NOT EXISTS idx_session_user ON chat_session (user_id, updated_at DESC)");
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
        log.info("[store] 表就绪（agent / chat_session / chat_message），默认 agent 已 seed");
    }

    /**
     * 新建会话；标题取首句前 30 字；只存 agent_id 引用（agentId 空 → default；覆盖空 → 不存，实时取 agent 模板）。
     * 之后的轮次从库读（findSystemPrompt），不再随每次请求的参数变——"会话选 agent 发起"的落地点。
     */
    public String createSession(String firstQuestion, String agentId, String systemPromptOverride, String userId) {
        String id = UUID.randomUUID().toString();
        String title = truncateTitle(firstQuestion);
        LocalDateTime now = LocalDateTime.now();
        jdbc.update("""
                INSERT INTO chat_session (id, title, agent_id, system_prompt, created_at, updated_at, user_id)
                VALUES (?,?,?,?,?,?,?)""",
                id, title,
                isBlank(agentId) ? DEFAULT_AGENT_ID : agentId,
                isBlank(systemPromptOverride) ? null : systemPromptOverride.strip(),
                now, now,
                isBlank(userId) ? com.study.agent.chat.domain.model.User.LOCAL_ID : userId);
        return id;
    }

    /**
     * 切换会话绑定的 agent：只改引用，历史/消息不动，下一轮 findBinding 按新 agent 组装（DSH recompose 语义）。
     * 同时清空会话级 system_prompt 覆盖——它优先级最高，不清则换了 agent 也不生效；
     * 切换的意图就是换人设，旧覆盖一并丢弃（留痕里会说明）。
     * 返回是否命中（false = 会话不存在）。
     */
    public boolean switchAgent(String sessionId, String agentId) {
        return jdbc.update("""
                UPDATE chat_session SET agent_id = ?, system_prompt = NULL, updated_at = ?
                WHERE id = ?""",
                agentId, LocalDateTime.now(), sessionId) > 0;
    }

    /**
     * 事件消息（role=event）：agent 切换等操作留痕。不进模型上下文（findRecentMessages 排除），仅界面展示。
     * metaJson 借用 params_json 列存（该列对 user 消息存参数快照，同为“大 JSON 整块存 TEXT 不解析不索引”）。
     * 目前零消费方（前端只读 content）；事件类型多了或出现结构化消费方时，再提统一事件信封（type + payload）。
     */
    public void appendEvent(com.study.agent.chat.domain.model.SessionEvent event) {
        jdbc.update("""
                INSERT INTO chat_message (session_id, role, content, params_json, created_at)
                VALUES (?,?,?,?,?)""",
                event.sessionId(), ROLE_EVENT, event.content(), toJsonSafe(event.payload()), event.at());
        touchSession(event.sessionId());
    }

    /** 会话用量汇总（token 账本读模型，实时 SUM）。会话不存在返回 null。 */
    public com.study.agent.chat.domain.model.SessionUsage usageOf(String sessionId) {
        return jdbc.query("""
                SELECT COUNT(*) AS msgs,
                       COUNT(*) FILTER (WHERE role = 'user') AS user_msgs,
                       COUNT(*) FILTER (WHERE role = 'assistant') AS assistant_msgs,
                       SUM(prompt_tokens) AS prompt_tokens,
                       SUM(completion_tokens) AS completion_tokens,
                       SUM(total_tokens) AS total_tokens
                FROM chat_message WHERE session_id = ?""",
                (rs, i) -> new com.study.agent.chat.domain.model.SessionUsage(
                        rs.getInt("msgs"), rs.getInt("user_msgs"), rs.getInt("assistant_msgs"),
                        intOrNull(rs, "prompt_tokens"), intOrNull(rs, "completion_tokens"),
                        intOrNull(rs, "total_tokens")),
                sessionId).stream().findFirst().orElse(null);
    }

    /** SUM(int) 在 PG JDBC 返回 Long（无行时 null），避免强转 ClassCastException。 */
    private static Integer intOrNull(java.sql.ResultSet rs, String col) throws java.sql.SQLException {
        long v = rs.getLong(col);
        return rs.wasNull() ? null : (int) v;
    }

    private String toJsonSafe(Object value) {
        try {
            return new com.fasterxml.jackson.databind.ObjectMapper().writeValueAsString(value);
        } catch (Exception e) {
            return null;
        }
    }

    /** 会话当前的 agent 绑定 + 生效人设（切换/续轮共用的一条 SQL）：会话覆盖 > agent 模板 > 内置默认。 */
    public AgentBinding findBinding(String sessionId) {
        List<AgentBinding> rows = jdbc.query("""
                SELECT s.agent_id, COALESCE(a.name, s.agent_id) AS agent_name,
                       COALESCE(NULLIF(s.system_prompt, ''), a.system_prompt, ?) AS system_prompt
                FROM chat_session s LEFT JOIN agent a ON a.id = s.agent_id
                WHERE s.id = ?""",
                (rs, i) -> new AgentBinding(
                        rs.getString("agent_id"), rs.getString("agent_name"), rs.getString("system_prompt")),
                DEFAULT_SYSTEM_PROMPT, sessionId);
        return rows.isEmpty() ? null : rows.get(0);
    }

    /** 会话生效人设：委托 findBinding（同一 COALESCE，避免两处优先级漂移）。会话不存在返回 null。 */
    public String findSystemPrompt(String sessionId) {
        AgentBinding binding = findBinding(sessionId);
        return binding == null ? null : binding.systemPrompt();
    }

    /** 内置默认 agent 的人设（CLI 一次性问答用，不经过会话）。agent 行缺失时回退 seed 常量。 */
    public String findDefaultSystemPrompt() {
        List<String> rows = jdbc.query(
                "SELECT system_prompt FROM agent WHERE id = ?",
                (rs, i) -> rs.getString("system_prompt"),
                DEFAULT_AGENT_ID);
        return rows.isEmpty() || rows.get(0) == null ? DEFAULT_SYSTEM_PROMPT : rows.get(0);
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
                    (session_id, role, content, reasoning, requested_model, served_model, params_json,
                     prompt_tokens, completion_tokens, total_tokens, reasoning_tokens,
                     finish_reason, elapsed_millis, trace_json, created_at)
                VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?,?,?)""",
                sessionId, ROLE_ASSISTANT, turn.content(), turn.reasoning(),
                turn.requestedModel(), turn.servedModel(), turn.paramsJson(),
                turn.promptTokens(), turn.completionTokens(), turn.totalTokens(), turn.reasoningTokens(),
                turn.finishReason(), turn.elapsedMillis(), turn.traceJson(), LocalDateTime.now());
        touchSession(sessionId);
    }

    /** 会话列表（含已归档，前端分组渲染）：仅该用户的；归档在后，组内按最近更新排序；带当前绑定 agent（实时引用）。 */
    public List<SessionView> listSessions(String userId) {
        return jdbc.query("""
                SELECT s.id, s.title, s.updated_at, s.archived, s.agent_id,
                       COALESCE(a.name, s.agent_id) AS agent_name,
                       COUNT(m.id) AS message_count
                FROM chat_session s
                LEFT JOIN chat_message m ON m.session_id = s.id
                LEFT JOIN agent a ON a.id = s.agent_id
                WHERE s.user_id = ?
                GROUP BY s.id, s.title, s.updated_at, s.archived, s.agent_id, a.name
                ORDER BY s.archived ASC, s.updated_at DESC""",
                (rs, i) -> new SessionView(
                        rs.getString("id"), rs.getString("title"),
                        rs.getTimestamp("updated_at").toLocalDateTime(), rs.getInt("message_count"),
                        rs.getBoolean("archived"), rs.getString("agent_id"), rs.getString("agent_name")),
                userId);
    }

    /** 归档会话（软删除）。仅命中属于该用户的会话。返回是否命中。 */
    public boolean archiveSession(String sessionId, String userId) {
        return jdbc.update("UPDATE chat_session SET archived = TRUE WHERE id = ? AND user_id = ?", sessionId, userId) > 0;
    }

    /** 恢复归档会话。仅命中属于该用户的会话。返回是否命中。 */
    public boolean restoreSession(String sessionId, String userId) {
        return jdbc.update("UPDATE chat_session SET archived = FALSE WHERE id = ? AND user_id = ?", sessionId, userId) > 0;
    }

    /** 会话归属者（user_id）；会话不存在返回 null。 */
    public String findOwner(String sessionId) {
        List<String> rows = jdbc.query(
                "SELECT user_id FROM chat_session WHERE id = ?",
                (rs, i) -> rs.getString("user_id"), sessionId);
        return rows.isEmpty() ? null : rows.get(0);
    }

    /** 取最近 limit 条历史（只 role+content），正序返回。
     *
     * SQL 两段式是关键技巧：先用子查询倒序取最新 N 条，再正序排回——
     * “保留最近 N 条”在 SQL 里没有正向写法（没有 LIMIT -N），只能倒取再翻。
     * 走 idx_msg_session (session_id, id) 索引，倒序扫描在 N 条处即停。
     * role <> 'event'：事件消息（agent 切换留痕）不进模型上下文，也不占滑动窗口名额。
     */
    public List<HistoryMessage> findRecentMessages(String sessionId, int limit) {
        return jdbc.query("""
                SELECT role, content FROM (
                    SELECT id, role, content FROM chat_message
                    WHERE session_id = ? AND role <> 'event'
                    ORDER BY id DESC
                    LIMIT ?
                ) recent
                ORDER BY id ASC""",
                (rs, i) -> new HistoryMessage(rs.getString("role"), rs.getString("content")),
                sessionId, limit);
    }

    /** 会话详情：会话信息 + 全部消息（按时间正序）+ 生效人设（供前端链路首行直读）。会话不存在返回 null。 */
    public SessionDetail getSession(String sessionId) {
        List<SessionDetail> head = jdbc.query("""
                SELECT s.id, s.title, s.updated_at, s.archived, s.agent_id,
                       COALESCE(a.name, s.agent_id) AS agent_name,
                       COALESCE(NULLIF(s.system_prompt, ''), a.system_prompt, ?) AS system_prompt
                FROM chat_session s
                LEFT JOIN agent a ON a.id = s.agent_id
                WHERE s.id = ?""",
                (rs, i) -> new SessionDetail(
                        new SessionView(rs.getString("id"), rs.getString("title"),
                                rs.getTimestamp("updated_at").toLocalDateTime(), 0,
                                rs.getBoolean("archived"),
                                rs.getString("agent_id"), rs.getString("agent_name")),
                        List.of(),
                        rs.getString("system_prompt")),
                DEFAULT_SYSTEM_PROMPT, sessionId);
        if (head.isEmpty()) {
            return null;
        }
        List<MessageRow> messages = jdbc.query("""
                SELECT * FROM chat_message WHERE session_id = ? ORDER BY id""",
                messageRowMapper(), sessionId);
        SessionDetail detail = head.get(0);
        return new SessionDetail(detail.session(), messages, detail.systemPrompt());
    }

    private RowMapper<SessionView> sessionRowMapper() {
        return (rs, i) -> new SessionView(
                rs.getString("id"), rs.getString("title"),
                rs.getTimestamp("updated_at").toLocalDateTime(), rs.getInt("message_count"),
                rs.getBoolean("archived"), rs.getString("agent_id"), rs.getString("agent_name"));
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

    private static boolean isBlank(String value) {
        return value == null || value.isBlank();
    }

    private static String truncateTitle(String question) {
        String q = question == null ? "" : question.strip();
        return q.length() <= 30 ? q : q.substring(0, 30);
    }
}
