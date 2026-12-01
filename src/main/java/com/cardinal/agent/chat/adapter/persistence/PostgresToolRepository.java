package com.cardinal.agent.chat.adapter.persistence;

import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.annotation.PostConstruct;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

import java.sql.Timestamp;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

/**
 * tool 表仓储：工具注册表（工具管理）。
 *
 * 两类工具共用一张表：
 * - system（builtin=true）：Spring Bean 提供的功能说明书。启动时 upsert——
 *   description/schema_json 以代码为准（改代码即生效），enabled 保留用户上次的选择（界面可关）。
 *   不可删除（删了下次启动又会回来，语义混乱）。
 * - custom（builtin=false）：用户在界面创建的 HTTP 工具，http_json 存调用配置，可增删改启停。
 *
 * enabled 的语义是"是否随请求发给模型"：关掉 → 不进 tools 参数 → 模型根本不知道它存在，
 * 自然不会点单。这是最干净的"下线一个工具"的方式（对比：发给模型但执行时报"已禁用"——浪费 token 还诱发模型反复尝试）。
 *
 * 不引 Flyway，与项目其余表一致：CREATE TABLE IF NOT EXISTS 幂等建表。
 */
@Repository
public class PostgresToolRepository {

    /** 工具行视图：字段与 tool 表一一对应。schemaJson/httpJson 是 JSON 原文（不透明文本）。 */
    public record ToolRow(String id, String name, String type, String description,
                          String schemaJson, String httpJson, boolean enabled, boolean builtin) {
    }

    private final JdbcTemplate jdbc;
    private final ObjectMapper mapper;

    public PostgresToolRepository(JdbcTemplate jdbc, ObjectMapper mapper) {
        this.jdbc = jdbc;
        this.mapper = mapper;
    }

    @PostConstruct
    void initSchema() {
        jdbc.execute("""
                CREATE TABLE IF NOT EXISTS tool (
                    id          VARCHAR(36)  PRIMARY KEY,
                    name        VARCHAR(64)  NOT NULL UNIQUE,
                    type        VARCHAR(16)  NOT NULL,
                    description TEXT         NOT NULL,
                    schema_json TEXT         NOT NULL,
                    http_json   TEXT,
                    enabled     BOOLEAN      NOT NULL DEFAULT TRUE,
                    builtin     BOOLEAN      NOT NULL DEFAULT FALSE,
                    created_at  TIMESTAMP    NOT NULL,
                    updated_at  TIMESTAMP    NOT NULL
                )""");
    }

    /** 系统工具 upsert：说明书以代码为准覆盖；enabled/builtin 不动（用户的选择不丢）。 */
    public void upsertSystemTool(String name, String description, String schemaJson) {
        jdbc.update("""
                INSERT INTO tool (id, name, type, description, schema_json, enabled, builtin, created_at, updated_at)
                VALUES (?, ?, 'system', ?, ?, TRUE, TRUE, ?, ?)
                ON CONFLICT (name) DO UPDATE SET
                    description = EXCLUDED.description,
                    schema_json = EXCLUDED.schema_json,
                    updated_at  = EXCLUDED.updated_at""",
                UUID.randomUUID().toString(), name, description, schemaJson,
                Timestamp.valueOf(LocalDateTime.now()), Timestamp.valueOf(LocalDateTime.now()));
    }

    /** 全量列表（系统工具排前）。 */
    public List<ToolRow> listAll() {
        return jdbc.query("""
                SELECT id, name, type, description, schema_json, http_json, enabled, builtin
                FROM tool ORDER BY builtin DESC, name""",
                (rs, i) -> new ToolRow(rs.getString("id"), rs.getString("name"), rs.getString("type"),
                        rs.getString("description"), rs.getString("schema_json"), rs.getString("http_json"),
                        rs.getBoolean("enabled"), rs.getBoolean("builtin")));
    }

    /** 启用的工具行（注册表的"此刻可见"集合）。 */
    public List<ToolRow> findEnabled() {
        return listAll().stream().filter(ToolRow::enabled).toList();
    }

    public Optional<ToolRow> findById(String id) {
        return listAll().stream().filter(r -> r.id().equals(id)).findFirst();
    }

    public boolean nameExists(String name) {
        Integer n = jdbc.queryForObject("SELECT COUNT(*) FROM tool WHERE name = ?", Integer.class, name);
        return n != null && n > 0;
    }

    /** 创建自定义 HTTP 工具，返回新 id。 */
    public String createCustom(String name, String description, String schemaJson, String httpJson) {
        String id = UUID.randomUUID().toString();
        LocalDateTime now = LocalDateTime.now();
        jdbc.update("""
                INSERT INTO tool (id, name, type, description, schema_json, http_json, enabled, builtin, created_at, updated_at)
                VALUES (?, ?, 'custom', ?, ?, ?, TRUE, FALSE, ?, ?)""",
                id, name, description, schemaJson, httpJson, Timestamp.valueOf(now), Timestamp.valueOf(now));
        return id;
    }

    /** 更新自定义工具（全量）。返回 false = 不存在。 */
    public boolean updateCustom(String id, String name, String description, String schemaJson, String httpJson) {
        return jdbc.update("""
                UPDATE tool SET name = ?, description = ?, schema_json = ?, http_json = ?, updated_at = ?
                WHERE id = ? AND builtin = FALSE""",
                name, description, schemaJson, httpJson, Timestamp.valueOf(LocalDateTime.now()), id) > 0;
    }

    /** 启停（系统/自定义通用）。 */
    public boolean updateEnabled(String id, boolean enabled) {
        return jdbc.update("UPDATE tool SET enabled = ?, updated_at = ? WHERE id = ?",
                enabled, Timestamp.valueOf(LocalDateTime.now()), id) > 0;
    }

    /** 删除（仅 custom；builtin 由调用方先拒绝并给用户可读原因）。 */
    public boolean deleteCustom(String id) {
        return jdbc.update("DELETE FROM tool WHERE id = ? AND builtin = FALSE", id) > 0;
    }
}
