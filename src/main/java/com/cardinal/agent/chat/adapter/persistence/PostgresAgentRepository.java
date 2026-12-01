package com.cardinal.agent.chat.adapter.persistence;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.cardinal.agent.chat.domain.port.AgentRepository;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

import java.time.LocalDateTime;
import java.util.List;
import java.util.UUID;

/**
 * 仓储适配器：AgentRepository Port 的 PostgreSQL 实现（chat 上下文 · 基础设施层）。
 *
 * agent 表由 PostgresChatSessionRepository.initSchema 创建（含 tool_ids 列），本类只做 CRUD。
 * 工具白名单存 JSON 数组文本（null = 全部放行）——列类型 TEXT 足够，学习项目不上 JSONB 查询。
 */
@Component
public class PostgresAgentRepository implements AgentRepository {

    private static final Logger log = LoggerFactory.getLogger(PostgresAgentRepository.class);

    private final JdbcTemplate jdbc;
    private final ObjectMapper mapper;

    public PostgresAgentRepository(JdbcTemplate jdbc, ObjectMapper mapper) {
        this.jdbc = jdbc;
        this.mapper = mapper;
    }

    @Override
    public String create(String name, String systemPrompt, List<String> toolIds) {
        String id = UUID.randomUUID().toString();
        jdbc.update("INSERT INTO agent (id, name, system_prompt, tool_ids, created_at) VALUES (?,?,?,?,?)",
                id, name.strip(), systemPrompt.strip(), toJson(toolIds), LocalDateTime.now());
        return id;
    }

    @Override
    public List<AgentView> listAll() {
        return jdbc.query("""
                SELECT a.id, a.name, a.system_prompt, a.tool_ids, (a.id = 'default') AS builtin,
                       (SELECT COUNT(*) FROM chat_session s WHERE s.agent_id = a.id) AS session_count
                FROM agent a
                ORDER BY (a.id = 'default') DESC, a.created_at DESC""",
                this::mapRow);
    }

    @Override
    public AgentView get(String id) {
        List<AgentView> rows = jdbc.query("""
                SELECT a.id, a.name, a.system_prompt, a.tool_ids, (a.id = 'default') AS builtin,
                       (SELECT COUNT(*) FROM chat_session s WHERE s.agent_id = a.id) AS session_count
                FROM agent a
                WHERE a.id = ?""",
                this::mapRow, id);
        return rows.isEmpty() ? null : rows.get(0);
    }

    @Override
    public boolean update(String id, String name, String systemPrompt, List<String> toolIds) {
        return jdbc.update("UPDATE agent SET name = ?, system_prompt = ?, tool_ids = ? WHERE id = ?",
                name.strip(), systemPrompt.strip(), toJson(toolIds), id) > 0;
    }

    @Override
    public String delete(String id) {
        if ("default".equals(id)) {
            return "内置默认 agent 不可删除";
        }
        Integer used = jdbc.queryForObject(
                "SELECT COUNT(*) FROM chat_session WHERE agent_id = ?", Integer.class, id);
        if (used != null && used > 0) {
            return "仍有 " + used + " 个会话绑定该 agent，删除会导致它们的人设漂移，先解绑或归档会话";
        }
        return jdbc.update("DELETE FROM agent WHERE id = ?", id) > 0 ? null : "agent 不存在";
    }

    /** 行 → AgentView（tool_ids JSON 文本 → 列表；null/坏数据 = 全部放行）。 */
    private AgentView mapRow(java.sql.ResultSet rs, int i) throws java.sql.SQLException {
        return new AgentView(
                rs.getString("id"), rs.getString("name"), rs.getString("system_prompt"),
                parseToolIds(rs.getString("tool_ids")),
                rs.getBoolean("builtin"), rs.getInt("session_count"));
    }

    /** 工具白名单 JSON → 列表；null/空/坏数据一律视为"未设白名单"（全部放行），不因脏数据挂掉。 */
    private List<String> parseToolIds(String json) {
        if (json == null || json.isBlank()) {
            return List.of();
        }
        try {
            List<String> ids = mapper.readValue(json, new TypeReference<List<String>>() { });
            return ids == null ? List.of() : ids;
        } catch (Exception e) {
            log.warn("[store] agent tool_ids 解析失败，视为全部放行: {}", e.getMessage());
            return List.of();
        }
    }

    private String toJson(List<String> toolIds) {
        if (toolIds == null || toolIds.isEmpty()) {
            return null; // 空 = 全部放行，存 NULL
        }
        try {
            return mapper.writeValueAsString(toolIds);
        } catch (Exception e) {
            return null;
        }
    }
}
