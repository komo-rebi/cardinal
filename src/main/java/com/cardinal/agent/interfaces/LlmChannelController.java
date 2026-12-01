package com.cardinal.agent.interfaces;

import com.cardinal.agent.chat.domain.port.LlmChannelRepository;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;
import java.util.Map;
import java.util.NoSuchElementException;

/**
 * LLM 渠道管理 HTTP 入口：列表 / 新建 / 编辑 / 删除 / 设默认。
 *
 * 【契约】key 的安全边界：入参可传完整 key（新建/换 key），出参永远只有打码形态
 * （maskedKey）——完整 key 只活在服务端（llm_channel 表），前端编辑时不回填，
 * key 字段留空 = 保持原值。
 *
 * 【models 传参】兼容两种形态：JSON 数组 ["a","b"] 或逗号分隔字符串 "a,b"。
 */
@RestController
@RequestMapping("/api/channels")
public class LlmChannelController {

    private final LlmChannelRepository channels;

    public LlmChannelController(LlmChannelRepository channels) {
        this.channels = channels;
    }

    /** 新建/编辑请求体。models：模型清单（数组或逗号分隔串）；timeoutSeconds：超时秒数（缺省 120）。 */
    public record SaveRequest(String name, String baseUrl, String protocol, String apiKey,
                              Object models, Integer timeoutSeconds) {

        /** models 字段归一：数组或逗号串 → List。 */
        public List<String> modelList() {
            if (models == null) {
                return List.of();
            }
            if (models instanceof List<?> list) {
                return list.stream().map(String::valueOf).toList();
            }
            return List.of(String.valueOf(models).split(","));
        }
    }

    /** 渠道列表（key 打码；default 在前）。前端渠道下拉 + 渠道管理面板共用。 */
    @GetMapping
    public List<LlmChannelRepository.ChannelView> list() {
        return channels.listAll();
    }

    @PostMapping
    public ResponseEntity<Object> create(@RequestBody SaveRequest request) {
        try {
            String id = channels.create(request.name(), request.baseUrl(), request.protocol(),
                    request.apiKey(), request.modelList(), timeoutOr(request));
            return ResponseEntity.ok(Map.of("id", id));
        } catch (IllegalArgumentException e) {
            return ResponseEntity.badRequest().body(new ErrorMessage(e.getMessage()));
        } catch (org.springframework.dao.DuplicateKeyException e) {
            return ResponseEntity.status(HttpStatus.CONFLICT).body(new ErrorMessage("渠道名已存在: " + request.name()));
        }
    }

    @PutMapping("/{id}")
    public ResponseEntity<Object> update(@PathVariable String id, @RequestBody SaveRequest request) {
        try {
            String error = channels.update(id, request.name(), request.baseUrl(), request.protocol(),
                    request.apiKey(), request.modelList(), timeoutOr(request));
            if (error != null) {
                return ResponseEntity.status(HttpStatus.CONFLICT).body(new ErrorMessage(error));
            }
            return ResponseEntity.ok(Map.of("ok", true));
        } catch (IllegalArgumentException e) {
            return ResponseEntity.badRequest().body(new ErrorMessage(e.getMessage()));
        }
    }

    @DeleteMapping("/{id}")
    public ResponseEntity<Object> delete(@PathVariable String id) {
        String error = channels.delete(id);
        if (error != null) {
            return ResponseEntity.status(HttpStatus.CONFLICT).body(new ErrorMessage(error));
        }
        return ResponseEntity.ok(Map.of("ok", true));
    }

    /** 设为默认渠道（旧的默认自动让位）。 */
    @PutMapping("/{id}/default")
    public ResponseEntity<Object> setDefault(@PathVariable String id) {
        if (!channels.setDefault(id)) {
            throw new NoSuchElementException("渠道不存在: " + id);
        }
        return ResponseEntity.ok(Map.of("ok", true));
    }

    private static int timeoutOr(SaveRequest request) {
        return request.timeoutSeconds() == null ? 120 : request.timeoutSeconds();
    }

    record ErrorMessage(String error) {
    }
}
