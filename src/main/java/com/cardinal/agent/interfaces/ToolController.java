package com.cardinal.agent.interfaces;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.cardinal.agent.chat.adapter.persistence.PostgresToolRepository;
import com.cardinal.agent.chat.adapter.persistence.PostgresToolRepository.ToolRow;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;

/**
 * 工具管理 HTTP 入口：列表 / 创建 / 编辑 / 启停 / 删除。
 *
 * 权限矩阵：
 * - system（builtin=true）：只能启停（说明书以代码为准；删除在下次启动又会被 upsert 回来，语义混乱）
 * - custom：全生命周期可管理
 *
 * 自定义工具 = HTTP 工具：模型点单的参数 JSON 会原样 POST 到配置的 URL，
 * 所以 url 必填且必须 http(s)，schema 必须是合法 JSON（发给模型的参数说明书）。
 */
@RestController
public class ToolController {

    private static final Pattern NAME_PATTERN = Pattern.compile("^[a-zA-Z0-9_-]{1,64}$");

    private final PostgresToolRepository repository;
    private final ObjectMapper mapper;

    public ToolController(PostgresToolRepository repository, ObjectMapper mapper) {
        this.repository = repository;
        this.mapper = mapper;
    }

    /** 自定义工具的 HTTP 配置（与 HttpTool.HttpConfig 同形，接口层解耦不复用它）。 */
    public record HttpConfig(String url, Map<String, String> headers) {
    }

    /** 自定义工具创建/编辑入参。 */
    public record SaveRequest(String name, String description, Object schema, HttpConfig http) {
    }

    /** 列表视图：schema/http 解析成对象给前端（前端 JSON.stringify 回填表单）。 */
    public record ToolView(String id, String name, String type, String description,
                           Object schema, Object http, boolean enabled, boolean builtin) {
    }

    @GetMapping("/api/tools")
    public List<ToolView> list() {
        return repository.listAll().stream().map(this::toView).toList();
    }

    @PostMapping("/api/tools")
    public ResponseEntity<Object> create(@RequestBody SaveRequest request) {
        String error = validate(request, true);
        if (error != null) {
            return ResponseEntity.badRequest().body(Map.of("error", error));
        }
        if (repository.nameExists(request.name())) {
            return ResponseEntity.status(HttpStatus.CONFLICT).body(Map.of("error", "工具名已存在: " + request.name()));
        }
        String id = repository.createCustom(request.name(), request.description(),
                toJson(request.schema()), toJson(request.http()));
        return ResponseEntity.status(HttpStatus.CREATED).body(Map.of("id", id));
    }

    /** 编辑：仅 custom（系统工具 409）。 */
    @PutMapping("/api/tools/{id}")
    public ResponseEntity<Object> update(@PathVariable String id, @RequestBody SaveRequest request) {
        ToolRow row = repository.findById(id).orElse(null);
        if (row == null) {
            return ResponseEntity.status(HttpStatus.NOT_FOUND).body(Map.of("error", "工具不存在: " + id));
        }
        if (row.builtin()) {
            return ResponseEntity.status(HttpStatus.CONFLICT)
                    .body(Map.of("error", "系统工具不可编辑（说明书以代码为准），只能启停"));
        }
        String error = validate(request, false);
        if (error != null) {
            return ResponseEntity.badRequest().body(Map.of("error", error));
        }
        // 改名要查重（排除自身）
        if (!row.name().equals(request.name()) && repository.nameExists(request.name())) {
            return ResponseEntity.status(HttpStatus.CONFLICT).body(Map.of("error", "工具名已存在: " + request.name()));
        }
        return repository.updateCustom(id, request.name(), request.description(),
                toJson(request.schema()), toJson(request.http()))
                ? ResponseEntity.ok(Map.of("updated", true, "id", id))
                : ResponseEntity.status(HttpStatus.NOT_FOUND).body(Map.of("error", "工具不存在: " + id));
    }

    /** 启停：系统/自定义通用。关掉 = 不再随请求发给模型。 */
    @PutMapping("/api/tools/{id}/enabled")
    public ResponseEntity<Object> setEnabled(@PathVariable String id, @RequestBody Map<String, Boolean> body) {
        Boolean enabled = body == null ? null : body.get("enabled");
        if (enabled == null) {
            return ResponseEntity.badRequest().body(Map.of("error", "enabled 必填（true/false）"));
        }
        return repository.updateEnabled(id, enabled)
                ? ResponseEntity.ok(Map.of("id", id, "enabled", enabled))
                : ResponseEntity.status(HttpStatus.NOT_FOUND).body(Map.of("error", "工具不存在: " + id));
    }

    /** 删除：仅 custom（系统工具 409）。 */
    @DeleteMapping("/api/tools/{id}")
    public ResponseEntity<Object> delete(@PathVariable String id) {
        ToolRow row = repository.findById(id).orElse(null);
        if (row == null) {
            return ResponseEntity.status(HttpStatus.NOT_FOUND).body(Map.of("error", "工具不存在: " + id));
        }
        if (row.builtin()) {
            return ResponseEntity.status(HttpStatus.CONFLICT)
                    .body(Map.of("error", "系统工具不可删除，只能停用"));
        }
        repository.deleteCustom(id);
        return ResponseEntity.ok(Map.of("deleted", true, "id", id));
    }

    private ToolView toView(ToolRow row) {
        return new ToolView(row.id(), row.name(), row.type(), row.description(),
                parse(row.schemaJson()), parse(row.httpJson()), row.enabled(), row.builtin());
    }

    private Object parse(String json) {
        if (json == null || json.isBlank()) {
            return null;
        }
        try {
            return mapper.readValue(json, Object.class); // Object 而非 Map：schema/http 可能是任意 JSON 形状
        } catch (Exception e) {
            return null;
        }
    }

    private String toJson(Object o) {
        try {
            return mapper.writeValueAsString(o);
        } catch (Exception e) {
            throw new IllegalArgumentException("JSON 序列化失败", e);
        }
    }

    private String validate(SaveRequest request, boolean requireName) {
        if (request == null) {
            return "请求体不能为空";
        }
        if (requireName || request.name() != null) {
            if (request.name() == null || request.name().isBlank()) {
                return "name 不能为空";
            }
            if (!NAME_PATTERN.matcher(request.name()).matches()) {
                return "name 只能含字母/数字/下划线/连字符，长度 1-64（它是发给模型的 function.name）";
            }
        }
        if (request.description() == null || request.description().isBlank()) {
            return "description 不能为空（它是模型决定用不用这个工具的依据）";
        }
        if (request.schema() == null || toJson(request.schema()).isBlank()) {
            return "schema 不能为空（参数的 JSON Schema）";
        }
        try {
            // 必须是 JSON 对象：参数说明书是 {"type":"object",...}；字符串会被双重序列化成合法 JSON 字面量而骗过 readTree
            if (!mapper.readTree(toJson(request.schema())).isObject()) {
                return "schema 必须是 JSON 对象（如 {\"type\":\"object\",...}）";
            }
        } catch (Exception e) {
            return "schema 不是合法 JSON: " + e.getMessage();
        }
        if (request.http() == null || request.http().url() == null || request.http().url().isBlank()) {
            return "url 不能为空（模型点单的参数将 POST 到这个地址）";
        }
        String url = request.http().url().trim();
        if (!url.startsWith("http://") && !url.startsWith("https://")) {
            return "url 必须以 http:// 或 https:// 开头";
        }
        return null;
    }
}
