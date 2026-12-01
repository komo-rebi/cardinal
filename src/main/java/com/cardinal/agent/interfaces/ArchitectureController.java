package com.cardinal.agent.interfaces;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;

import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;

/**
 * 架构自省页接口：运行时读真实数据库 schema 动态生成，跟随架构变动自动变化。
 *
 * 为什么做成自省而不是静态文档：学习项目结构天天变，手写文档必然腐烂；
 * 表清单/列/行数全部实时查 information_schema，加表加列页面自动出现。
 * 设计理念（树形真源/append-only/params_json 变脸）属于"不变的部分"，手写在页面里。
 */
@RestController
public class ArchitectureController {

    /** 表名白名单：information_schema 查出来的表名只可能是标识符，防御性校验后再拼 SQL。 */
    private static final Pattern TABLE_NAME = Pattern.compile("[a-z_][a-z0-9_]*");

    private static final DateTimeFormatter FORMATTER = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss");

    private final JdbcTemplate jdbc;

    public ArchitectureController(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    /** 架构全景：数据库元信息 + 全部表（列+行数）+ 最近一个工具轮的会话树样例。 */
    @GetMapping("/api/architecture")
    public Object architecture() {
        Map<String, Object> out = new HashMap<>();
        out.put("generatedAt", LocalDateTime.now().format(FORMATTER));

        // 数据库产品与版本（一眼看出存储引擎）
        try {
            String version = jdbc.queryForObject("SELECT version()", String.class);
            out.put("dbVersion", version == null ? "" : version.split(",")[0].split(" on ")[0]);
        } catch (Exception e) {
            out.put("dbVersion", "unknown");
        }

        // 全部用户表：列定义 + 行数（实时，加表/加列自动出现）
        List<String> tables = jdbc.queryForList(
                "SELECT table_name FROM information_schema.tables WHERE table_schema='public' ORDER BY table_name",
                String.class);
        List<Map<String, Object>> tableInfos = new ArrayList<>();
        for (String t : tables) {
            if (!TABLE_NAME.matcher(t).matches()) {
                continue;
            }
            List<Map<String, Object>> cols = jdbc.queryForList(
                    "SELECT column_name, data_type, is_nullable, column_default "
                            + "FROM information_schema.columns WHERE table_schema='public' AND table_name=? "
                            + "ORDER BY ordinal_position", t);
            Long rows;
            try {
                rows = jdbc.queryForObject("SELECT count(*) FROM \"" + t + "\"", Long.class);
            } catch (Exception e) {
                rows = -1L;
            }
            Map<String, Object> info = new HashMap<>();
            info.put("table", t);
            info.put("rows", rows);
            info.put("columns", cols);
            tableInfos.add(info);
        }
        out.put("tables", tableInfos);

        // 会话树样例：最近一个含工具行会话的全部节点（前端画成树，真实数据自动跟随）
        out.put("sampleTree", sampleTree());

        return out;
    }

    /** 最近一个含 tool 行的会话的节点序列（content 截到 120 字，敏感字段不返回）。 */
    private Map<String, Object> sampleTree() {
        Map<String, Object> out = new HashMap<>();
        try {
            List<String> ids = jdbc.queryForList(
                    "SELECT session_id FROM chat_message WHERE role='tool' AND entry_type='message' "
                            + "GROUP BY session_id ORDER BY max(id) DESC LIMIT 1", String.class);
            if (ids.isEmpty()) {
                out.put("empty", true);
                return out;
            }
            String sid = ids.get(0);
            out.put("sessionId", sid);
            out.put("title", jdbc.queryForObject(
                    "SELECT title FROM chat_session WHERE id=?", String.class, sid));
            List<Map<String, Object>> nodes = jdbc.queryForList(
                    "SELECT entry_id, parent_id, role, substr(content,1,120) AS content, params_json "
                            + "FROM chat_message WHERE session_id=? AND entry_type='message' ORDER BY id", sid);
            // params_json 只保留键名清单（结构比值更重要，且避免把协议原文灌给页面）
            List<Map<String, Object>> clean = new ArrayList<>();
            for (Map<String, Object> n : nodes) {
                Map<String, Object> c = new HashMap<>(n);
                Object pj = c.remove("params_json");
                if (pj != null && !String.valueOf(pj).isBlank()) {
                    List<String> keys = new ArrayList<>();
                    try {
                        com.fasterxml.jackson.databind.JsonNode node =
                                new com.fasterxml.jackson.databind.ObjectMapper().readTree(String.valueOf(pj));
                        node.fieldNames().forEachRemaining(keys::add);
                    } catch (Exception ignore) {
                        keys.add("(非JSON)");
                    }
                    c.put("paramsKeys", keys);
                }
                clean.add(c);
            }
            out.put("nodes", clean);
        } catch (Exception e) {
            out.put("empty", true);
            out.put("error", String.valueOf(e.getMessage()));
        }
        return out;
    }
}
