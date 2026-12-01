package com.cardinal.agent.interfaces;

import com.cardinal.agent.chat.domain.port.AgentRepository;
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

/**
 * agent 管理 HTTP 入口：列表 / 创建 / 编辑 / 删除。
 *
 * 契约：name 与 systemPrompt 必填；toolIds（工具白名单）可选，空/缺省 = 全部放行。
 * 删除保护：内置 default、仍被会话引用的 agent → 409（错误原因在 error 字段）。
 */
@RestController
public class AgentController {

    private final AgentRepository agents;

    public AgentController(AgentRepository agents) {
        this.agents = agents;
    }

    public record SaveRequest(String name, String systemPrompt, List<String> toolIds) {
    }

    @GetMapping("/api/agents")
    public List<AgentRepository.AgentView> list() {
        return agents.listAll();
    }

    @PostMapping("/api/agents")
    public ResponseEntity<Object> create(@RequestBody SaveRequest request) {
        String error = validate(request);
        if (error != null) {
            return ResponseEntity.badRequest().body(Map.of("error", error));
        }
        String id = agents.create(request.name(), request.systemPrompt(), request.toolIds());
        return ResponseEntity.status(HttpStatus.CREATED).body(Map.of("id", id));
    }

    @PutMapping("/api/agents/{id}")
    public ResponseEntity<Object> update(@PathVariable String id, @RequestBody SaveRequest request) {
        String error = validate(request);
        if (error != null) {
            return ResponseEntity.badRequest().body(Map.of("error", error));
        }
        return agents.update(id, request.name(), request.systemPrompt(), request.toolIds())
                ? ResponseEntity.ok(Map.of("updated", true, "id", id))
                : ResponseEntity.status(HttpStatus.NOT_FOUND).body(Map.of("error", "agent 不存在: " + id));
    }

    @DeleteMapping("/api/agents/{id}")
    public ResponseEntity<Object> delete(@PathVariable String id) {
        String rejectReason = agents.delete(id);
        if (rejectReason != null) {
            return ResponseEntity.status(HttpStatus.CONFLICT).body(Map.of("error", rejectReason));
        }
        return ResponseEntity.ok(Map.of("deleted", true, "id", id));
    }

    private static String validate(SaveRequest request) {
        if (request == null || request.name() == null || request.name().isBlank()) {
            return "name 不能为空";
        }
        if (request.systemPrompt() == null || request.systemPrompt().isBlank()) {
            return "systemPrompt 不能为空";
        }
        return null;
    }
}
