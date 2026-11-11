package com.study.agent.chat.adapter.persistence;

import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.annotation.PostConstruct;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.stereotype.Component;

import com.study.agent.chat.domain.model.SessionEntry;
import com.study.agent.chat.domain.model.ToolCall;
import com.study.agent.chat.domain.port.ChatSessionRepository;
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

    /** 存储层类型（entry_type 列）的 message 值：payload 解析只对对话消息生效（event 载荷投影不消费）。 */
    private static final String ENTRY_TYPE_MESSAGE = "message";
    private static final String ROLE_ASSISTANT = "assistant";
    private static final String ROLE_TOOL = "tool";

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
        initEntryTreeSchema();
        backfillEntryTree();
        log.info("[store] 表就绪（agent / chat_session / chat_message），默认 agent 已 seed");
    }

    /**
     * 会话树化 DDL（幂等，纯加法，行为零变化）：chat_message 加树三件套（entry_id/parent_id/entry_type），
     * chat_session 加当前位置指针（leaf_entry_id）。entry_type 存储层类型与 role（LLM 角色）分层——
     * user/assistant/tool 是消息内部的角色，message/event/compaction/context_edit 是存储条目的类型。
     */
    private void initEntryTreeSchema() {
        jdbc.execute("ALTER TABLE chat_message ADD COLUMN IF NOT EXISTS entry_id VARCHAR(12)");
        jdbc.execute("ALTER TABLE chat_message ADD COLUMN IF NOT EXISTS parent_id VARCHAR(12)");
        jdbc.execute("ALTER TABLE chat_message ADD COLUMN IF NOT EXISTS entry_type VARCHAR(16) NOT NULL DEFAULT 'message'");
        // PG 唯一索引不去重 NULL：回填前/失败行多个 NULL 不冲突，幂等安全
        jdbc.execute("CREATE UNIQUE INDEX IF NOT EXISTS uk_msg_entry ON chat_message (entry_id)");
        jdbc.execute("CREATE INDEX IF NOT EXISTS idx_msg_parent ON chat_message (session_id, parent_id)");
        jdbc.execute("ALTER TABLE chat_session ADD COLUMN IF NOT EXISTS leaf_entry_id VARCHAR(12)");
    }

    /**
     * 旧数据回填（只补空行，WHERE 幂等，可重复执行）：
     * entry_id = id 的 8-hex；parent = 同会话按 id 排序的前一行 entry_id（线性链=退化树）；
     * entry_type 按 role 区分（旧 role=event 的行 → event）。leaf 回填为每会话最新一行的 entry_id。
     * leaf 加 WHERE leaf_entry_id IS NULL：未来回滚改了指针后重启不被这里拉回最新——指针一旦设定归运行时管。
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

    /** 新条目 id：8-hex 随机（UUID 去横线前 8 位）。全局唯一由 uk_msg_entry 兑现，碰撞概率对学习项目足够。 */
    private static String newEntryId() {
        return UUID.randomUUID().toString().replace("-", "").substring(0, 8);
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
     * 持久化一个条目（所有入库动作的唯一落点）：INSERT 一行树条目 + 推进 leaf 指针（顺带 touch updated_at）。
     * entryId 由领域树生成后经 Draft.withEntryId 带进来，实现照抄落库；null 时兜底生成（防御，正常路径不触发）。
     * entry_type/role 两列的值由领域枚举 {@link SessionEntry.Type} 对齐（存储值不变，旧数据零迁移）。
     */
    @Override
    public String saveEntry(SessionEntry.Draft d) {
        String entryId = d.entryId() != null ? d.entryId() : newEntryId();
        jdbc.update("""
                INSERT INTO chat_message
                    (session_id, entry_id, parent_id, entry_type, role, content, params_json,
                     reasoning, requested_model, served_model,
                     prompt_tokens, completion_tokens, total_tokens, reasoning_tokens,
                     finish_reason, elapsed_millis, trace_json, created_at)
                VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?)""",
                d.sessionId(), entryId, d.parentId(), d.entryType().storageType(), d.entryType().storageRole(),
                d.content(), d.paramsJson(),
                d.reasoning(), d.requestedModel(), d.servedModel(),
                d.promptTokens(), d.completionTokens(), d.totalTokens(), d.reasoningTokens(),
                d.finishReason(), d.elapsedMillis(), d.traceJson(), LocalDateTime.now());
        // leaf 推进 + 会话更新时间：append-only 树上 leaf 永远指向最新事实，无需调用方手动维护
        jdbc.update("UPDATE chat_session SET leaf_entry_id = ?, updated_at = ? WHERE id = ?",
                entryId, LocalDateTime.now(), d.sessionId());
        return entryId;
    }

    /**
     * 读会话全部条目（时间正序，含所有分支）——SessionTree.of 的构建原料；路径计算在领域聚合里。
     * 全量扫描走 idx_msg_session (session_id, id) 索引；未来会话树变大时可加 findPath（递归 CTE）优化——
     * 投影正确性的真源在领域内存投影，这只是加载端的性能选项，不再是契约。
     * payload 在这里解析成领域结构（Jackson 只出现在 adapter，领域投影不碰 JSON）；解析失败归入无载荷。
     */
    @Override
    public List<SessionEntry> loadEntries(String sessionId) {
        return jdbc.query("""
                SELECT entry_id, parent_id, entry_type, role, content, params_json, created_at
                  FROM chat_message WHERE session_id = ? ORDER BY id""",
                (rs, i) -> {
                    String storageType = rs.getString("entry_type");
                    String role = rs.getString("role");
                    SessionEntry.Payload payload = parsePayload(storageType, role, rs.getString("params_json"));
                    return new SessionEntry(
                            rs.getString("entry_id"), rs.getString("parent_id"),
                            SessionEntry.Type.fromStorage(storageType, role, payload),
                            rs.getString("content"), payload,
                            rs.getTimestamp("created_at").toLocalDateTime());
                }, sessionId);
    }

    /** 当前位置指针。会话不存在或无消息 → null。 */
    @Override
    public String loadLeafEntryId(String sessionId) {
        List<String> rows = jdbc.query(
                "SELECT leaf_entry_id FROM chat_session WHERE id = ?",
                (rs, i) -> rs.getString("leaf_entry_id"), sessionId);
        return rows.isEmpty() ? null : rows.get(0);
    }

    /** 显式写位置指针（回滚/分支切换的未来入口）：不 touch updated_at——切分支不算"会话有新消息"。 */
    @Override
    public void saveLeafEntryId(String sessionId, String entryId) {
        jdbc.update("UPDATE chat_session SET leaf_entry_id = ? WHERE id = ?", entryId, sessionId);
    }

    // ---- params_json → 领域载荷（读侧）：只建模投影消费的两种形状，其余归入无载荷 ----

    /**
     * 条目载荷解析：assistant 行的 {toolCalls:[…]} → 点单载荷；tool 行的 {toolCallId:"…"} → 挂接载荷。
     * 解析失败（空/坏 JSON/形状不认识）一律归入无载荷——投影侧的脏数据退化语义由此保证，不因脏数据挂掉。
     */
    private SessionEntry.Payload parsePayload(String storageType, String role, String paramsJson) {
        if (!ENTRY_TYPE_MESSAGE.equals(storageType) || paramsJson == null || paramsJson.isBlank()) {
            return SessionEntry.Payload.absent();
        }
        java.util.Map<String, Object> meta = parseParamsSafe(paramsJson);
        if (meta == null) {
            return SessionEntry.Payload.absent();
        }
        if (ROLE_ASSISTANT.equals(role)) {
            Object calls = meta.get("toolCalls");
            if (calls instanceof List<?> list && !list.isEmpty()) {
                List<ToolCall> parsed = parseToolCalls((List<Object>) list);
                return parsed.isEmpty() ? SessionEntry.Payload.absent() : SessionEntry.Payload.ofToolCalls(parsed);
            }
            return SessionEntry.Payload.absent();
        }
        if (ROLE_TOOL.equals(role)) {
            Object callId = meta.get("toolCallId");
            return callId instanceof String id && !id.isEmpty()
                    ? SessionEntry.Payload.ofToolCallId(id) : SessionEntry.Payload.absent();
        }
        return SessionEntry.Payload.absent();
    }

    /** params_json 宽松解析：空/坏 JSON 返回 null（不因脏数据挂掉）。 */
    @SuppressWarnings("unchecked")
    private java.util.Map<String, Object> parseParamsSafe(String json) {
        try {
            Object v = mapper.readValue(json, Object.class);
            return v instanceof java.util.Map<?, ?> m ? (java.util.Map<String, Object>) m : null;
        } catch (Exception e) {
            return null;
        }
    }

    /** 存根载荷 toolCalls 数组 → ToolCall 领域列表；坏数据退化为空（上游归入无载荷 → 投影按普通 assistant 走）。 */
    private List<ToolCall> parseToolCalls(List<Object> raw) {
        try {
            return mapper.convertValue(raw,
                    mapper.getTypeFactory().constructCollectionType(List.class, ToolCall.class));
        } catch (Exception e) {
            log.warn("[store] 存根行 toolCalls 解析失败，归入无载荷（投影退化为普通 assistant 消息）: {}", e.getMessage());
            return List.of();
        }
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
