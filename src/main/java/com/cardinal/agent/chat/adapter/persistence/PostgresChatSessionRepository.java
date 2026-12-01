package com.cardinal.agent.chat.adapter.persistence;

import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.annotation.PostConstruct;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.stereotype.Component;

import com.cardinal.agent.chat.domain.model.valueobj.LlmResponse;
import com.cardinal.agent.chat.domain.model.entity.SessionNode;
import com.cardinal.agent.chat.domain.model.valueobj.ToolCall;
import com.cardinal.agent.chat.domain.model.valueobj.Usage;
import com.cardinal.agent.chat.domain.port.ChatSessionRepository;
import com.cardinal.agent.chat.domain.port.ChatSessionRepository.MessageRow;
import static com.cardinal.agent.chat.domain.port.ChatSessionRepository.DEFAULT_AGENT_ID;
import static com.cardinal.agent.chat.domain.port.ChatSessionRepository.DEFAULT_AGENT_NAME;
import static com.cardinal.agent.chat.domain.port.ChatSessionRepository.DEFAULT_SYSTEM_PROMPT;
import com.cardinal.agent.chat.domain.port.ChatSessionRepository.SessionDetail;
import com.cardinal.agent.chat.domain.port.ChatSessionRepository.SessionView;

import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * 仓储适配器：ChatSessionRepository Port 的 PostgreSQL 实现（chat 上下文 · 基础设施层）。
 *
 * 【职责】领域节点（SessionNode 三类）↔ chat_message 表列 的双向映射，别无他事：
 * - 树结构/投影/不变量的真源在领域聚合 Session，这里不做任何路径计算
 * - 历史遗留的"事件留痕行"（entry_type=event）在读侧被链穿透：不产出节点，
 *   子节点挂接点直接指到它的上游——旧数据（含切换 agent 留痕）行为不变
 * - 表结构用 CREATE TABLE IF NOT EXISTS / ADD COLUMN IF NOT EXISTS 自动建：幂等，不引 Flyway
 */
@Component
public class PostgresChatSessionRepository implements ChatSessionRepository {

    private static final Logger log = LoggerFactory.getLogger(PostgresChatSessionRepository.class);

    private final JdbcTemplate jdbc;
    private final ObjectMapper mapper;

    public PostgresChatSessionRepository(JdbcTemplate jdbc, ObjectMapper mapper) {
        this.jdbc = jdbc;
        this.mapper = mapper;
    }

    /** 启动时自动建表：幂等，已存在则跳过。 */
    @PostConstruct
    void initSchema() {
        // agent 实体表：会话绑定的"人设模板"
        jdbc.execute("""
                CREATE TABLE IF NOT EXISTS agent (
                    id            VARCHAR(36) PRIMARY KEY,
                    name          VARCHAR(64)  NOT NULL,
                    system_prompt TEXT         NOT NULL,
                    created_at    TIMESTAMP    NOT NULL
                )""");
        // 工具白名单（JSON 数组文本；null = 全部放行）
        jdbc.execute("ALTER TABLE agent ADD COLUMN IF NOT EXISTS tool_ids TEXT");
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
        jdbc.execute("ALTER TABLE chat_session ADD COLUMN IF NOT EXISTS archived BOOLEAN NOT NULL DEFAULT FALSE");
        // agent 绑定（创建时定型）；system_prompt 为历史遗留的会话级覆盖列（新代码不再写入，读侧兜底）
        jdbc.execute("ALTER TABLE chat_session ADD COLUMN IF NOT EXISTS agent_id VARCHAR(36) NOT NULL DEFAULT '" + DEFAULT_AGENT_ID + "'");
        jdbc.execute("ALTER TABLE chat_session ADD COLUMN IF NOT EXISTS system_prompt TEXT");
        jdbc.execute("ALTER TABLE chat_session ADD COLUMN IF NOT EXISTS user_id VARCHAR(64) NOT NULL DEFAULT '" + com.cardinal.agent.chat.domain.model.valueobj.User.LOCAL_ID + "'");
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
        // 树三件套（entry_id/parent_id/entry_type）+ leaf 指针
        jdbc.execute("ALTER TABLE chat_message ADD COLUMN IF NOT EXISTS entry_id VARCHAR(12)");
        jdbc.execute("ALTER TABLE chat_message ADD COLUMN IF NOT EXISTS parent_id VARCHAR(12)");
        jdbc.execute("ALTER TABLE chat_message ADD COLUMN IF NOT EXISTS entry_type VARCHAR(16) NOT NULL DEFAULT 'message'");
        jdbc.execute("CREATE UNIQUE INDEX IF NOT EXISTS uk_msg_entry ON chat_message (entry_id)");
        jdbc.execute("CREATE INDEX IF NOT EXISTS idx_msg_parent ON chat_message (session_id, parent_id)");
        jdbc.execute("ALTER TABLE chat_session ADD COLUMN IF NOT EXISTS leaf_entry_id VARCHAR(12)");
        backfillEntryTree();
        log.info("[store] 表就绪（agent / chat_session / chat_message），默认 agent 已 seed");
    }

    /**
     * 旧数据回填（只补空行，WHERE 幂等，可重复执行）：
     * entry_id = id 的 8-hex；parent = 同会话按 id 排序的前一行 entry_id（线性链=退化树）；
     * leaf 回填为每会话最新一行的 entry_id（已设定的指针不覆盖）。
     */
    private void backfillEntryTree() {
        int rows = jdbc.update("""
                WITH ordered AS (
                  SELECT id, LAG(id) OVER (PARTITION BY session_id ORDER BY id) AS prev_id
                  FROM chat_message
                )
                UPDATE chat_message m SET
                  entry_id   = lower(lpad(to_hex(m.id), 8, '0')),
                  parent_id  = (SELECT lower(lpad(to_hex(o.prev_id), 8, '0')) FROM ordered o WHERE o.id = m.id),
                  entry_type = CASE WHEN m.role = 'event' THEN 'event' ELSE 'message' END
                WHERE m.entry_id IS NULL""");
        jdbc.update("""
                UPDATE chat_session s SET leaf_entry_id =
                  (SELECT entry_id FROM chat_message m
                    WHERE m.session_id = s.id AND m.entry_id IS NOT NULL
                    ORDER BY id DESC LIMIT 1)
                WHERE s.leaf_entry_id IS NULL""");
        if (rows > 0) {
            log.info("[store] 旧数据已回填为会话树：{} 行获得 entry_id/parent_id（线性链=退化树）", rows);
        }
    }

    // ---- 写：节点 → 表列 ----

    /**
     * 持久化一个节点（所有入库的唯一落点）：INSERT 一行 + 推进 leaf 指针（顺带 touch updated_at）。
     * 映射：用户输入→role=user；模型调用→role=assistant（点单时 params_json 带全部 calls，
     * 说话时统计列带计费）；工具结果→role=tool（params_json 带 toolCallId 挂接点）。
     */
    @Override
    public String saveNode(String sessionId, SessionNode node, String displayJson) {
        String entryId = node.nodeId();
        String role;
        String content;
        String paramsJson;
        String reasoning = null;
        Usage usage = null;
        String traceJson = null;

        // 三类节点 → 表列（Java 17 的 switch 模式匹配还是 preview，用 instanceof 链）
        if (node instanceof SessionNode.UserInput u) {
            role = "user";
            content = u.text();
            paramsJson = null;
        } else if (node instanceof SessionNode.LlmCall call) {
            role = "assistant";
            usage = call.usage();
            traceJson = call.traceJson();
            if (call.response() instanceof LlmResponse.TextAnswer t) {
                content = t.content() == null ? "" : t.content();
                reasoning = t.reasoningContent();
                paramsJson = displayJson; // 展示附件（工具明细/时间线快照），协议不需要
            } else if (call.response() instanceof LlmResponse.ToolCallRequest r) {
                content = ""; // 模型不说话只点单，协议上 content 为空
                paramsJson = toJson(Map.of("toolCalls", r.calls()));
            } else {
                content = "";
                paramsJson = null;
            }
        } else if (node instanceof SessionNode.ToolResult r) {
            role = "tool";
            content = r.result() == null ? "" : r.result();
            Map<String, Object> meta = new HashMap<>();
            meta.put("toolCallId", r.toolCallId());
            if (r.toolName() != null) meta.put("toolName", r.toolName());
            if (r.argumentsJson() != null) meta.put("argumentsJson", r.argumentsJson());
            if (r.failed()) meta.put("failed", true);
            paramsJson = toJson(meta);
        } else {
            // 防御：未知节点类型不落库（sealed 穷尽后不可达）
            throw new IllegalStateException("未知节点类型: " + node.getClass());
        }

        jdbc.update("""
                INSERT INTO chat_message
                    (session_id, entry_id, parent_id, entry_type, role, content, params_json,
                     reasoning, requested_model, served_model,
                     prompt_tokens, completion_tokens, total_tokens, reasoning_tokens,
                     finish_reason, elapsed_millis, trace_json, created_at)
                VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?)""",
                sessionId, entryId, node.parentId(), "message", role, content, paramsJson,
                reasoning,
                usage == null ? null : usage.requestedModel(),
                usage == null ? null : usage.servedModel(),
                usage == null ? null : usage.promptTokens(),
                usage == null ? null : usage.completionTokens(),
                usage == null ? null : usage.totalTokens(),
                usage == null ? null : usage.reasoningTokens(),
                usage == null ? null : usage.finishReason(),
                usage == null ? null : usage.elapsedMillis(),
                traceJson, node.at());
        // leaf 推进 + 会话更新时间：append-only 树上 leaf 永远指向最新事实
        jdbc.update("UPDATE chat_session SET leaf_entry_id = ?, updated_at = ? WHERE id = ?",
                entryId, LocalDateTime.now(), sessionId);
        return entryId;
    }

    // ---- 读：表列 → 节点（含历史 EVENT 行的链穿透） ----

    @Override
    public List<SessionNode> loadNodes(String sessionId) {
        List<RawRow> rows = jdbc.query("""
                SELECT entry_id, parent_id, entry_type, role, content, params_json, reasoning,
                       requested_model, served_model, prompt_tokens, completion_tokens, total_tokens,
                       reasoning_tokens, finish_reason, elapsed_millis, trace_json, created_at
                  FROM chat_message WHERE session_id = ? ORDER BY id""",
                (rs, i) -> new RawRow(
                        rs.getString("entry_id"), rs.getString("parent_id"), rs.getString("entry_type"),
                        rs.getString("role"), rs.getString("content"), rs.getString("params_json"),
                        rs.getString("reasoning"), rs.getString("requested_model"), rs.getString("served_model"),
                        (Integer) rs.getObject("prompt_tokens"), (Integer) rs.getObject("completion_tokens"),
                        (Integer) rs.getObject("total_tokens"), (Integer) rs.getObject("reasoning_tokens"),
                        rs.getString("finish_reason"), (Integer) rs.getObject("elapsed_millis"),
                        rs.getString("trace_json"), rs.getTimestamp("created_at").toLocalDateTime()),
                sessionId);

        Map<String, RawRow> byId = new HashMap<>();
        rows.forEach(r -> byId.put(r.entryId(), r));

        List<SessionNode> nodes = new ArrayList<>();
        for (RawRow r : rows) {
            if ("event".equals(r.entryType())) {
                continue; // 历史留痕行：不产出节点（其子行的挂接点在下面穿透到上游）
            }
            String parentId = resolveNonEventParent(byId, r.parentId());
            switch (r.role()) {
                case "user" -> nodes.add(new SessionNode.UserInput(
                        r.entryId(), parentId, r.content(), r.createdAt()));
                case "assistant" -> {
                    List<ToolCall> calls = parseToolCalls(r.paramsJson());
                    LlmResponse response = calls.isEmpty()
                            ? new LlmResponse.TextAnswer(r.content(), r.reasoning())
                            : new LlmResponse.ToolCallRequest(calls);
                    nodes.add(new SessionNode.LlmCall(r.entryId(), parentId, response,
                            new Usage(r.requestedModel(), r.servedModel(), r.promptTokens(), r.completionTokens(),
                                    r.totalTokens(), r.reasoningTokens(), r.finishReason(), r.elapsedMillis()),
                            r.traceJson(), r.createdAt()));
                }
                case "tool" -> {
                    Map<String, Object> meta = parseParamsSafe(r.paramsJson());
                    String toolCallId = meta == null ? null : (String) meta.get("toolCallId");
                    Object toolName = meta == null ? null : meta.get("toolName");
                    Object arguments = meta == null ? null : meta.get("argumentsJson");
                    nodes.add(new SessionNode.ToolResult(r.entryId(), parentId, toolCallId,
                            toolName instanceof String s ? s : null,
                            arguments instanceof String s ? s : null,
                            r.content(),
                            meta != null && Boolean.TRUE.equals(meta.get("failed")),
                            r.createdAt()));
                }
                default -> { /* 未知角色：跳过（存储协议变更要显式感知的旧策略在此放宽为跳过） */ }
            }
        }
        return nodes;
    }

    /** 链穿透：向上跳过历史 EVENT 行，返回第一个非 EVENT 祖先（无 EVENT 时原样返回）。 */
    private static String resolveNonEventParent(Map<String, RawRow> byId, String parentId) {
        String cursor = parentId;
        int depth = 0;
        while (cursor != null && depth++ < 100) {
            RawRow row = byId.get(cursor);
            if (row == null || !"event".equals(row.entryType())) {
                return cursor;
            }
            cursor = row.parentId();
        }
        return null;
    }

    /**
     * 当前位置指针。会话不存在或无消息 → null。
     * leaf 指向历史 EVENT 留痕行（或其祖先有 EVENT）时向上穿透：leaf 必须指向领域节点。
     */
    @Override
    public String loadLeafNodeId(String sessionId) {
        List<String> rows = jdbc.query(
                "SELECT s.leaf_entry_id FROM chat_session s WHERE s.id = ?",
                (rs, i) -> rs.getString(1), sessionId);
        String leaf = rows.isEmpty() ? null : rows.get(0);
        if (leaf == null) {
            return null;
        }
        Map<String, RawRow> chain = loadIdTypeParentChain(sessionId);
        return resolveNonEventParent(chain, leaf);
    }

    /** 读会话全部行的 (entry_id → entry_type/parent_id) 索引：链穿透用。 */
    private Map<String, RawRow> loadIdTypeParentChain(String sessionId) {
        Map<String, RawRow> byId = new HashMap<>();
        jdbc.query("SELECT entry_id, entry_type, parent_id FROM chat_message WHERE session_id = ?",
                rs -> {
                    byId.put(rs.getString("entry_id"),
                            new RawRow(rs.getString("entry_id"), rs.getString("parent_id"),
                                    rs.getString("entry_type"), null, null, null, null, null, null,
                                    null, null, null, null, null, null, null, null));
                },
                sessionId);
        return byId;
    }

    @Override
    public void saveLeafNodeId(String sessionId, String nodeId) {
        jdbc.update("UPDATE chat_session SET leaf_entry_id = ? WHERE id = ?", nodeId, sessionId);
    }

    // ---- params_json 解析（读侧）：坏数据退化，不因脏数据挂掉 ----

    /** 存根/结果行的 params_json → ToolCall 列表；坏数据退化为空列表（上层按普通 assistant 处理）。 */
    private List<ToolCall> parseToolCalls(String paramsJson) {
        if (paramsJson == null || paramsJson.isBlank()) {
            return List.of();
        }
        try {
            Map<String, Object> meta = parseParamsSafe(paramsJson);
            if (meta == null || !(meta.get("toolCalls") instanceof List<?> raw) || raw.isEmpty()) {
                return List.of();
            }
            return mapper.convertValue(raw,
                    mapper.getTypeFactory().constructCollectionType(List.class, ToolCall.class));
        } catch (Exception e) {
            log.warn("[store] 存根行 toolCalls 解析失败，投影退化为普通 assistant 消息: {}", e.getMessage());
            return List.of();
        }
    }

    /** params_json 宽松解析：空/坏 JSON 返回 null。 */
    @SuppressWarnings("unchecked")
    private Map<String, Object> parseParamsSafe(String json) {
        if (json == null || json.isBlank()) {
            return null;
        }
        try {
            Object v = mapper.readValue(json, Object.class);
            return v instanceof Map<?, ?> m ? (Map<String, Object>) m : null;
        } catch (Exception e) {
            return null;
        }
    }

    private String toJson(Object value) {
        if (value == null) {
            return null;
        }
        try {
            return mapper.writeValueAsString(value);
        } catch (Exception e) {
            return "{\"error\":\"serialize failed: " + e.getMessage().replace("\"", "'") + "\"}";
        }
    }

    // ---- 会话管理 ----

    public String createSession(String firstQuestion, String agentId, String userId) {
        String id = UUID.randomUUID().toString();
        String title = truncateTitle(firstQuestion);
        LocalDateTime now = LocalDateTime.now();
        jdbc.update("""
                INSERT INTO chat_session (id, title, agent_id, created_at, updated_at, user_id)
                VALUES (?,?,?,?,?,?)""",
                id, title,
                isBlank(agentId) ? DEFAULT_AGENT_ID : agentId,
                now, now,
                isBlank(userId) ? com.cardinal.agent.chat.domain.model.valueobj.User.LOCAL_ID : userId);
        return id;
    }

    /** 会话当前的 agent 绑定 + 生效人设：agent 模板优先（会话级覆盖列是历史遗留，仅兜底）。 */
    public AgentBinding findBinding(String sessionId) {
        List<AgentBinding> rows = jdbc.query("""
                SELECT s.agent_id, COALESCE(a.name, s.agent_id) AS agent_name,
                       COALESCE(NULLIF(a.system_prompt, ''), NULLIF(s.system_prompt, ''), ?) AS system_prompt
                FROM chat_session s LEFT JOIN agent a ON a.id = s.agent_id
                WHERE s.id = ?""",
                (rs, i) -> new AgentBinding(
                        rs.getString("agent_id"), rs.getString("agent_name"), rs.getString("system_prompt")),
                DEFAULT_SYSTEM_PROMPT, sessionId);
        return rows.isEmpty() ? null : rows.get(0);
    }

    /** 会话生效人设：委托 findBinding（同一优先级，避免两处漂移）。会话不存在返回 null。 */
    public String findSystemPrompt(String sessionId) {
        AgentBinding binding = findBinding(sessionId);
        return binding == null ? null : binding.systemPrompt();
    }

    /** 内置默认 agent 的人设（CLI 一次性问答用）。agent 行缺失时回退 seed 常量。 */
    public String findDefaultSystemPrompt() {
        List<String> rows = jdbc.query(
                "SELECT system_prompt FROM agent WHERE id = ?",
                (rs, i) -> rs.getString("system_prompt"),
                DEFAULT_AGENT_ID);
        return rows.isEmpty() || rows.get(0) == null ? DEFAULT_SYSTEM_PROMPT : rows.get(0);
    }

    /** 会话列表（含已归档）：仅该用户的；归档在后，组内按最近更新排序。 */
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

    public boolean archiveSession(String sessionId, String userId) {
        return jdbc.update("UPDATE chat_session SET archived = TRUE WHERE id = ? AND user_id = ?", sessionId, userId) > 0;
    }

    public boolean restoreSession(String sessionId, String userId) {
        return jdbc.update("UPDATE chat_session SET archived = FALSE WHERE id = ? AND user_id = ?", sessionId, userId) > 0;
    }

    public String findOwner(String sessionId) {
        List<String> rows = jdbc.query(
                "SELECT user_id FROM chat_session WHERE id = ?",
                (rs, i) -> rs.getString("user_id"), sessionId);
        return rows.isEmpty() ? null : rows.get(0);
    }

    /** 会话详情：头部 + 全部消息行 + 生效人设。会话不存在返回 null。 */
    public SessionDetail getSession(String sessionId) {
        List<SessionDetail> head = jdbc.query("""
                SELECT s.id, s.title, s.updated_at, s.archived, s.agent_id,
                       COALESCE(a.name, s.agent_id) AS agent_name,
                       COALESCE(NULLIF(a.system_prompt, ''), NULLIF(s.system_prompt, ''), ?) AS system_prompt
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

    private RowMapper<MessageRow> messageRowMapper() {
        return (rs, i) -> new MessageRow(
                rs.getLong("id"), rs.getString("entry_id"), rs.getString("parent_id"),
                rs.getString("role"), rs.getString("content"),
                rs.getString("params_json"), rs.getString("reasoning"),
                rs.getString("requested_model"), rs.getString("served_model"),
                (Integer) rs.getObject("prompt_tokens"), (Integer) rs.getObject("completion_tokens"),
                (Integer) rs.getObject("total_tokens"), (Integer) rs.getObject("reasoning_tokens"),
                rs.getString("finish_reason"), (Integer) rs.getObject("elapsed_millis"),
                rs.getString("trace_json"), rs.getTimestamp("created_at").toLocalDateTime());
    }

    /** 会话用量汇总（token 账本读模型，实时 SUM）。会话不存在返回 null。 */
    public com.cardinal.agent.chat.domain.model.valueobj.SessionUsage usageOf(String sessionId) {
        return jdbc.query("""
                SELECT COUNT(*) AS msgs,
                       COUNT(*) FILTER (WHERE role = 'user') AS user_msgs,
                       COUNT(*) FILTER (WHERE role = 'assistant') AS assistant_msgs,
                       SUM(prompt_tokens) AS prompt_tokens,
                       SUM(completion_tokens) AS completion_tokens,
                       SUM(total_tokens) AS total_tokens
                FROM chat_message WHERE session_id = ?""",
                (rs, i) -> new com.cardinal.agent.chat.domain.model.valueobj.SessionUsage(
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

    private static boolean isBlank(String value) {
        return value == null || value.isBlank();
    }

    private static String truncateTitle(String question) {
        String q = question == null ? "" : question.strip();
        return q.length() <= 30 ? q : q.substring(0, 30);
    }

    /** 原始行（穿透前的存储行）：读侧中间结构，不出本类。 */
    private record RawRow(String entryId, String parentId, String entryType, String role, String content,
                          String paramsJson, String reasoning, String requestedModel, String servedModel,
                          Integer promptTokens, Integer completionTokens, Integer totalTokens,
                          Integer reasoningTokens, String finishReason, Integer elapsedMillis,
                          String traceJson, LocalDateTime createdAt) {
    }
}
