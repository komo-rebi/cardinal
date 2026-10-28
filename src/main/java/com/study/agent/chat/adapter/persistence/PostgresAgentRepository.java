package com.study.agent.chat.adapter.persistence;

import com.study.agent.chat.domain.port.AgentRepository;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

import java.time.LocalDateTime;
import java.util.List;
import java.util.UUID;

/**
 * 仓储适配器：AgentRepository Port 的 PostgreSQL 实现（chat 上下文 · 基础设施层）。
 *
 * agent / chat_session 表由 PostgresChatSessionRepository.initSchema 创建（启动时一次性），
 * 本类只做 CRUD；JDBC 直写 SQL 的理由同 ChatSessionRepository（学习期看得见每条 SQL）。
 */
@Component
public class PostgresAgentRepository implements AgentRepository {

    private final JdbcTemplate jdbc;

    public PostgresAgentRepository(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    @Override
    public String create(String name, String systemPrompt) {
        String id = UUID.randomUUID().toString();
        jdbc.update("INSERT INTO agent (id, name, system_prompt, created_at) VALUES (?,?,?,?)",
                id, name.strip(), systemPrompt.strip(), LocalDateTime.now());
        return id;
    }

    @Override
    public List<AgentView> listAll() {
        return jdbc.query("""
                SELECT a.id, a.name, a.system_prompt, (a.id = 'default') AS builtin,
                       (SELECT COUNT(*) FROM chat_session s WHERE s.agent_id = a.id) AS session_count
                FROM agent a
                ORDER BY (a.id = 'default') DESC, a.created_at DESC""",
                (rs, i) -> new AgentView(
                        rs.getString("id"), rs.getString("name"), rs.getString("system_prompt"),
                        rs.getBoolean("builtin"), rs.getInt("session_count")));
    }

    @Override
    public AgentView get(String id) {
        List<AgentView> rows = jdbc.query("""
                SELECT a.id, a.name, a.system_prompt, (a.id = 'default') AS builtin,
                       (SELECT COUNT(*) FROM chat_session s WHERE s.agent_id = a.id) AS session_count
                FROM agent a
                WHERE a.id = ?""",
                (rs, i) -> new AgentView(
                        rs.getString("id"), rs.getString("name"), rs.getString("system_prompt"),
                        rs.getBoolean("builtin"), rs.getInt("session_count")),
                id);
        return rows.isEmpty() ? null : rows.get(0);
    }

    @Override
    public boolean update(String id, String name, String systemPrompt) {
        return jdbc.update("UPDATE agent SET name = ?, system_prompt = ? WHERE id = ?",
                name.strip(), systemPrompt.strip(), id) > 0;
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
}
