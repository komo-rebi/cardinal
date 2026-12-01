package com.cardinal.agent.chat.adapter.persistence;

import com.cardinal.agent.chat.domain.model.entity.LlmChannel;
import com.cardinal.agent.chat.domain.port.LlmChannelRepository;
import com.cardinal.agent.infra.LlmProperties;
import jakarta.annotation.PostConstruct;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.UUID;

/**
 * 仓储适配器：LlmChannelRepository Port 的 PostgreSQL 实现（llm_channel 表）。
 *
 * 【seed 策略】启动时表空则从 application.yml/.env 的 llm.* 建「默认渠道」——
 * 老部署升级到多渠道时零手工迁移：原来配什么，升级后默认渠道就是什么，行为不变。
 * 其余渠道（pi 的多渠道配置）由外部一次性导入脚本/界面手工添加，代码不感知来源。
 */
@Component
public class PostgresLlmChannelRepository implements LlmChannelRepository {

    private static final Logger log = LoggerFactory.getLogger(PostgresLlmChannelRepository.class);

    /** 内置默认渠道 id（seed 固定值，与 agent 表的 default 同一哲学）。 */
    public static final String DEFAULT_ID = "default";

    private final JdbcTemplate jdbc;
    private final LlmProperties properties;

    public PostgresLlmChannelRepository(JdbcTemplate jdbc, LlmProperties properties) {
        this.jdbc = jdbc;
        this.properties = properties;
    }

    @PostConstruct
    void initSchema() {
        jdbc.execute("""
                CREATE TABLE IF NOT EXISTS llm_channel (
                    id              VARCHAR(36)  PRIMARY KEY,
                    name            VARCHAR(64)  NOT NULL UNIQUE,
                    base_url        VARCHAR(255) NOT NULL,
                    protocol        VARCHAR(16)  NOT NULL DEFAULT 'openai',
                    api_key         TEXT         NOT NULL,
                    models          TEXT         NOT NULL,
                    timeout_seconds INTEGER      NOT NULL DEFAULT 120,
                    is_default      BOOLEAN      NOT NULL DEFAULT FALSE,
                    created_at      TIMESTAMP    NOT NULL
                )""");
        seedDefaultIfEmpty();
    }

    /** 表空时 seed 默认渠道（来自 application.yml/.env 的 llm.*）：老配置无缝升级为多渠道。 */
    private void seedDefaultIfEmpty() {
        Integer count = jdbc.queryForObject("SELECT COUNT(*) FROM llm_channel", Integer.class);
        if (count != null && count > 0) {
            return;
        }
        List<String> models = properties.modelCandidates();
        if (models.isEmpty()) {
            models = List.of(properties.model());
        }
        jdbc.update("""
                INSERT INTO llm_channel (id, name, base_url, protocol, api_key, models, timeout_seconds, is_default, created_at)
                VALUES (?,?,?,?,?,?,?,?,?)""",
                DEFAULT_ID, "默认渠道", properties.baseUrl(), properties.protocolOrDefault(),
                properties.apiKey(), String.join(",", models), properties.timeoutSeconds(), true, LocalDateTime.now());
        log.info("[store] llm_channel 表空，已从 application.yml/.env seed 默认渠道: {} / {}", properties.baseUrl(), models);
    }

    // ---- 视图读（key 打码）----

    @Override
    public List<ChannelView> listAll() {
        return jdbc.query("""
                SELECT id, name, base_url, protocol, api_key, models, timeout_seconds, is_default
                FROM llm_channel
                ORDER BY is_default DESC, created_at ASC""",
                this::mapView);
    }

    @Override
    public ChannelView get(String id) {
        List<ChannelView> rows = jdbc.query(
                "SELECT id, name, base_url, protocol, api_key, models, timeout_seconds, is_default "
                        + "FROM llm_channel WHERE id = ?",
                this::mapView, id);
        return rows.isEmpty() ? null : rows.get(0);
    }

    @Override
    public ChannelView findDefault() {
        List<ChannelView> rows = jdbc.query(
                "SELECT id, name, base_url, protocol, api_key, models, timeout_seconds, is_default "
                        + "FROM llm_channel WHERE is_default = TRUE LIMIT 1",
                this::mapView);
        return rows.isEmpty() ? null : rows.get(0);
    }

    // ---- 聚合读（完整 key，仅服务端用）----

    @Override
    public LlmChannel loadAggregate(String id) {
        List<LlmChannel> rows = jdbc.query(
                "SELECT id, name, base_url, protocol, api_key, models, timeout_seconds, is_default "
                        + "FROM llm_channel WHERE id = ?",
                this::mapAggregate, id);
        return rows.isEmpty() ? null : rows.get(0);
    }

    @Override
    public LlmChannel loadDefaultAggregate() {
        List<LlmChannel> rows = jdbc.query(
                "SELECT id, name, base_url, protocol, api_key, models, timeout_seconds, is_default "
                        + "FROM llm_channel WHERE is_default = TRUE LIMIT 1",
                this::mapAggregate);
        return rows.isEmpty() ? null : rows.get(0);
    }

    // ---- 写 ----

    @Override
    public String create(String name, String baseUrl, String protocol, String apiKey,
                         List<String> models, int timeoutSeconds) {
        // 聚合构造器做校验（fail fast：名字重复靠表 UNIQUE 约束兜底）
        new LlmChannel(UUID.randomUUID().toString(), name, baseUrl, protocol, apiKey,
                models, timeoutSeconds, false);
        String id = UUID.randomUUID().toString();
        jdbc.update("""
                INSERT INTO llm_channel (id, name, base_url, protocol, api_key, models, timeout_seconds, is_default, created_at)
                VALUES (?,?,?,?,?,?,?,?,?)""",
                id, name.strip(), baseUrl.strip(), protocol.strip().toLowerCase(), apiKey.strip(),
                joinModels(models), timeoutSeconds, false, LocalDateTime.now());
        // 全表没有默认时，新渠道自动成为默认（保证唯一可用出口）
        if (findDefault() == null) {
            jdbc.update("UPDATE llm_channel SET is_default = TRUE WHERE id = ?", id);
        }
        return id;
    }

    @Override
    public String update(String id, String name, String baseUrl, String protocol, String apiKey,
                         List<String> models, int timeoutSeconds) {
        ChannelView existing = get(id);
        if (existing == null) {
            return "渠道不存在";
        }
        String finalKey = (apiKey == null || apiKey.isBlank()) ? loadRawKey(id) : apiKey.strip();
        // 校验构造（不落库，只为 fail fast 的人话报错）
        new LlmChannel(id, name, baseUrl, protocol, finalKey, models, timeoutSeconds, existing.defaultChannel());
        jdbc.update("""
                UPDATE llm_channel SET name=?, base_url=?, protocol=?, api_key=?, models=?, timeout_seconds=?
                WHERE id=?""",
                name.strip(), baseUrl.strip(), protocol.strip().toLowerCase(), finalKey,
                joinModels(models), timeoutSeconds, id);
        return null;
    }

    @Override
    public String delete(String id) {
        ChannelView existing = get(id);
        if (existing == null) {
            return "渠道不存在";
        }
        if (existing.defaultChannel()) {
            return "默认渠道不可删除（先把别的渠道设为默认）";
        }
        jdbc.update("DELETE FROM llm_channel WHERE id = ?", id);
        return null;
    }

    @Override
    public boolean setDefault(String id) {
        // 唯一默认：先全清再指派（两步在事务语义上不严格，但单机单写场景足够）
        jdbc.update("UPDATE llm_channel SET is_default = FALSE WHERE is_default = TRUE");
        return jdbc.update("UPDATE llm_channel SET is_default = TRUE WHERE id = ?", id) > 0;
    }

    // ---- 行映射 ----

    private ChannelView mapView(java.sql.ResultSet rs, int i) throws java.sql.SQLException {
        return new ChannelView(
                rs.getString("id"), rs.getString("name"), rs.getString("base_url"),
                rs.getString("protocol"), mask(rs.getString("api_key")),
                splitModels(rs.getString("models")), rs.getInt("timeout_seconds"), rs.getBoolean("is_default"));
    }

    private LlmChannel mapAggregate(java.sql.ResultSet rs, int i) throws java.sql.SQLException {
        return new LlmChannel(
                rs.getString("id"), rs.getString("name"), rs.getString("base_url"),
                rs.getString("protocol"), rs.getString("api_key"),
                splitModels(rs.getString("models")), rs.getInt("timeout_seconds"), rs.getBoolean("is_default"));
    }

    /** 编辑时保持原 key 的原值读取（view 里只有打码形态）。 */
    private String loadRawKey(String id) {
        return jdbc.query("SELECT api_key FROM llm_channel WHERE id = ?",
                (rs, i) -> rs.getString("api_key"), id).stream().findFirst().orElse("");
    }

    private static String mask(String key) {
        if (key == null || key.length() <= 6) {
            return "****";
        }
        return key.substring(0, 6) + "****";
    }

    private static List<String> splitModels(String csv) {
        if (csv == null || csv.isBlank()) {
            return List.of();
        }
        return Arrays.stream(csv.split(","))
                .map(String::trim).filter(s -> !s.isEmpty()).distinct()
                .toList();
    }

    private static String joinModels(List<String> models) {
        List<String> clean = new ArrayList<>(models == null ? List.of() : models).stream()
                .map(String::trim).filter(s -> !s.isEmpty()).distinct().toList();
        return String.join(",", clean);
    }
}
