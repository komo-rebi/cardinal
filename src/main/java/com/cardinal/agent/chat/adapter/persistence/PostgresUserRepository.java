package com.cardinal.agent.chat.adapter.persistence;

import com.cardinal.agent.chat.domain.model.valueobj.User;
import com.cardinal.agent.chat.domain.port.UserRepository;
import jakarta.annotation.PostConstruct;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

import java.sql.Timestamp;
import java.time.LocalDateTime;
import java.util.Optional;

/**
 * User 仓储的 PostgreSQL 实现（chat_user 表）。
 *
 * 表结构与 seed 集中在 {@link PostgresChatSessionRepository}——同库同事务边界，
 * 由它统一 @PostConstruct 初始化（学习项目不引 Flyway，沿用 IF NOT EXISTS 幂等建表）。
 */
@Repository
public class PostgresUserRepository implements UserRepository {

    private static final Logger log = LoggerFactory.getLogger(PostgresUserRepository.class);

    private final JdbcTemplate jdbc;

    public PostgresUserRepository(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    @PostConstruct
    void initSchema() {
        jdbc.execute("""
                CREATE TABLE IF NOT EXISTS chat_user (
                    id         VARCHAR(64)  PRIMARY KEY,
                    name       VARCHAR(80)  NOT NULL,
                    created_at TIMESTAMP    NOT NULL
                )""");
        jdbc.update("""
                INSERT INTO chat_user (id, name, created_at)
                VALUES (?, ?, ?)
                ON CONFLICT (id) DO NOTHING""",
                User.LOCAL_ID, User.LOCAL_NAME, LocalDateTime.now());
        log.info("[store] chat_user 表就绪，默认用户 {} 已 seed", User.LOCAL_ID);
    }

    @Override
    public User ensure(String userId) {
        jdbc.update("""
                INSERT INTO chat_user (id, name, created_at)
                VALUES (?, ?, ?)
                ON CONFLICT (id) DO NOTHING""",
                userId, "用户-" + userId, LocalDateTime.now());
        return findById(userId).orElseThrow();
    }

    @Override
    public Optional<User> findById(String userId) {
        return jdbc.query("""
                        SELECT id, name, created_at FROM chat_user WHERE id = ?""",
                        (rs, i) -> new User(rs.getString("id"), rs.getString("name"),
                                rs.getTimestamp("created_at").toLocalDateTime()),
                        userId)
                .stream().findFirst();
    }
}
