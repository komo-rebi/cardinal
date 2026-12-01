package com.cardinal.agent.interfaces;

import com.fasterxml.jackson.annotation.JsonProperty;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.cardinal.agent.chat.domain.model.valueobj.LlmCallTrace;
import com.cardinal.agent.chat.domain.model.valueobj.SessionUsage;
import com.cardinal.agent.chat.domain.model.valueobj.Usage;
import com.cardinal.agent.chat.application.ChatAppService;
import com.cardinal.agent.chat.application.ChatEvent;
import com.cardinal.agent.chat.domain.port.ChatSessionRepository;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import java.time.format.DateTimeFormatter;
import java.util.List;
import java.util.Map;
import java.util.NoSuchElementException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * 多轮对话 HTTP 入口：POST /api/chat（带 sessionId 自动携带历史；不带则新建会话）。
 *
 * 【本次目标】学习计划 2「多轮对话」：同一 sessionId 连续提问，模型能引用前几轮内容
 * 【完成标准】请求体的 messages = [system, 历史若干轮, 本轮 user]，见返回的 trace.requestBody
 *
 * 兼容性：所有新参数均可省略，旧调用 {"message": "..."} 行为不变。
 */
@RestController
public class ChatController {

    private static final Logger log = LoggerFactory.getLogger(ChatController.class);
    private static final int UPSTREAM_ERROR_STATUS = HttpStatus.BAD_GATEWAY.value();
    /** SSE 专用线程池：循环在后台线程跑，事件逐个推给 emitter；daemon 保证进程可退。 */
    private static final ExecutorService SSE_POOL = Executors.newFixedThreadPool(4, r -> {
        Thread t = new Thread(r, "chat-sse");
        t.setDaemon(true);
        return t;
    });

    private final ChatAppService chatService;
    private final ChatSessionRepository store;
    private final ObjectMapper mapper;

    public ChatController(ChatAppService chatService, ChatSessionRepository store, ObjectMapper mapper) {
        this.chatService = chatService;
        this.store = store;
        this.mapper = mapper;
    }

    /**
     * HTTP 入参：一次对话请求。只有 message 必填，其余全部可选。
     *
     * 三条约定，改代码前先看这里：
     * 1. null / 空串 = “不发送该字段”，由上游取默认值；不是“发一个 null 过去”。
     *    链路：界面留空 → 请求 JSON 里没有这个 key → 字段为 null → buildRequestBody 跳过 → 上游用默认值
     * 2. 用包装类型（Double/Integer）而不是 double/int：基本类型默认 0 会被误读成“用户设了 0”，
     *    而 temperature=0（最确定）和“没设置”是两种完全不同的语义。
     * 3. 采样类字段用协议原名接收（@JsonProperty）：Jackson 默认按组件名（topP）匹配 JSON，
     *    而前端/文档/线上字节都是 top_p，不加注解会静默丢参（已踩过一次）。
     * 4. 字段名必须与前端发送的 JSON key 逐字一致——Jackson 对未知字段静默丢弃（system vs
     *    systemPrompt 已踩过一次）。改任何一边，grep 另一边核对。
     *
     * 每个字段的原理与取值范围见 docs/llm参数速查.md。
     */
    public record AskRequest(
            String sessionId,
            /** 必填：用户这一轮的问题，作为 messages[1]。空白 → 400。 */
            String message,
            /** 可选：操作者身份。null/空 → 本机默认用户 u_local（无登录时代由调用方声明，登录引入后改为从凭据解析）。 */
            String userId,
            /** 可选：模型 ID。null/空 → 用所选渠道的默认模型（清单第一个）。 */
            String model,
            /** 可选：LLM 渠道 id（null/空 → 默认渠道）。前端从 /api/channels 下拉选。 */
            String channelId,
            /**
             * 可选：会话绑定的 agent id。仅在新会话创建时生效（绑定定型，之后不可换）。
             * null/空 → 内置 default。
             */
            String agentId,
            /** 可选 0~2（GLM 为 0~1）：随机性。低=稳定保守，高=发散有创意。null → 上游默认（通常 1）。 */
            Double temperature,
            /** 可选 0~1：核采样，只从累计概率前 p 的词里选。一般与 temperature 二选一调，同时调容易失控。 */
            @JsonProperty("top_p") Double topP,
            /** 可选：回复 token 上限。撞限 → finish_reason=length。注意推理模型的 reasoning token 也算在内，太小会导致 content 为空。 */
            @JsonProperty("max_tokens") Integer maxTokens,
            /** 可选：候选条数。>1 时 choices 有多项、成本 ×n；部分厂商（如 GLM）会直接忽略此参数。 */
            Integer n,
            /** 可选：停止词列表（最多 4 个）。命中即停止，且命中的内容不返回。null/空 → 不发送。 */
            List<String> stop,
            /** 可选 -2~2：正值抑制“已经出现过的话题”，鼓励模型引入新内容。 */
            @JsonProperty("presence_penalty") Double presencePenalty,
            /** 可选 -2~2：正值抑制“出现次数多的词”，降低复读。 */
            @JsonProperty("frequency_penalty") Double frequencyPenalty,
            /** 可选：固定后尽量复现同一输出（近似确定性，不保证）。做参数对照实验时用。 */
            Long seed
    ) {
    }

    /** 出参：回复 + 用量 + 终止原因 + 思考过程 + 模型 + 协议原文 + 会话生效人设与 agent + 工具使用。 */
    public record AskReply(
            String sessionId,
            String reply,
            String requestedModel,
            String servedModel,
            Integer choiceCount,
            UsageView usage,
            String finishReason,
            String reasoningContent,
            TraceView trace,
            String systemPrompt,
            String agentId,
            String agentName,
            /** 本次实际使用的 LLM 渠道名（多渠道展示用）。 */
            String channelName,
            /** 本轮工具执行明细（点单原文+结果原文，气泡内可折叠展示）；空 = 未用工具。 */
            java.util.List<ToolExecView> toolExecutions,
            /** 本轮完整执行时间线（多跳 LLM 调用/工具执行/落库动作，按发生顺序；含存储标注）。 */
            java.util.List<TimelineView> timeline
    ) {
    }

    /** 单次工具执行视图：模型点单原文 + 执行结果原文。 */
    public record ToolExecView(String toolName, String argumentsJson, String result) {
    }

    /** 执行时间线视图：一条发生过的动作 + 它存在哪里（db/log/memory）。id/parentId 为单轮内因果树坐标（旧数据 null → 前端平铺），漏传会让前端树缩进静默失效（上一单踩过：Exit 点不带字段，前端永远拿不到）。 */
    public record TimelineView(
            String id, String parentId,
            String at, String phase, String title, String storage, String storageNote, String detail) {
    }

    /** 用量视图。reasoningTokens 已包含在 completionTokens 里，缺失为 null。 */
    public record UsageView(int promptTokens, int completionTokens, int totalTokens, Integer reasoningTokens) {
    }

    public record TraceView(
            String url,
            String requestBody,
            String responseBody,
            int httpStatus,
            long elapsedMillis
    ) {
    }

    /**
     * SSE 流式端点：同一编排，事件逐个推给前端（事件化改造的第二个订阅者）。
     *
     * 【协议】data 每行一个 JSON（ChatEvent 序列化，自带 type 字段），按 type 分发；
     * 最后一条是 agent_completed（含完整 AskResult）或 agent_failed，随后 emitter 关闭。
     * 【同步端点不动】/api/chat 保持原样（前端零改动），两个订阅者互不干扰。
     */
    @PostMapping(value = "/api/chat/stream", produces = MediaType.TEXT_EVENT_STREAM_VALUE)
    public SseEmitter stream(@RequestBody AskRequest request) {
        if (request == null || request.message() == null || request.message().isBlank()) {
            throw new IllegalArgumentException("message 不能为空");
        }
        SseEmitter emitter = new SseEmitter(300_000L);
        SSE_POOL.execute(() -> {
            try {
                ChatAppService.AskResult result = chatService.askInSession(request.message(), toOptions(request),
                        request.sessionId(), request.userId(),
                        event -> {
                            try {
                                emitter.send(SseEmitter.event().name("chat")
                                        .data(mapper.writeValueAsString(event), MediaType.APPLICATION_JSON));
                            } catch (Exception e) {
                                log.warn("[sse] 推送失败（客户端可能已断开）: {}", e.getMessage());
                            }
                        });
                emitter.complete();
            } catch (Exception e) {
                // 编排异常（渠道404/LLM失败等）：补发 agent_failed 让前端能渲染错误，再正常关闭
                log.error("[sse] 流式提问失败: {}", e.getMessage());
                try {
                    emitter.send(SseEmitter.event().name("chat")
                            .data(mapper.writeValueAsString(new ChatEvent.AgentFailed(e.getMessage())),
                                    MediaType.APPLICATION_JSON));
                } catch (Exception ignore) {
                    // 客户端已断开，无需再推
                }
                emitter.complete();
            }
        });
        return emitter;
    }

    @PostMapping("/api/chat")
    public ResponseEntity<Object> ask(@RequestBody AskRequest request) {
        if (request == null || request.message() == null || request.message().isBlank()) {
            return ResponseEntity.badRequest().body(new ErrorMessage("message 不能为空"));
        }
        try {
            ChatAppService.AskResult result = chatService.askInSession(request.message(), toOptions(request), request.sessionId(), request.userId());
            return ResponseEntity.ok(toReply(result));
        } catch (NoSuchElementException e) {
            // 归属校验/会话不存在：404 语义（不泄露存在性），不能落到下面的 502
            return ResponseEntity.status(HttpStatus.NOT_FOUND).body(new ErrorMessage(e.getMessage()));
        } catch (IllegalArgumentException e) {
            // 请求参数非法（含 LlmChannel 模型-通道校验失败）：400 语义
            return ResponseEntity.badRequest().body(new ErrorMessage(e.getMessage()));
        } catch (RuntimeException e) {
            // 完整堆栈已由下层日志记录，这里给调用方一个简短原因
            log.error("[web] /api/chat 处理失败: {}", e.getMessage());
            return ResponseEntity.status(UPSTREAM_ERROR_STATUS)
                    .body(new ErrorMessage("LLM 调用失败: " + e.getMessage()));
        }
    }

    private static ChatAppService.AskOptions toOptions(AskRequest request) {
        // request.system() 已废弃（会话级人设覆盖移除）：agent 创建时定型，人设实时读 agent 表；字段仅保留兼容旧前端
        return new ChatAppService.AskOptions(
                request.model(),
                request.channelId(),
                request.agentId(),
                request.temperature(),
                request.topP(),
                request.maxTokens(),
                request.n(),
                request.stop(),
                request.presencePenalty(),
                request.frequencyPenalty(),
                request.seed());
    }

    private static AskReply toReply(ChatAppService.AskResult result) {
        Usage usage = result.usage();
        LlmCallTrace trace = result.trace();
        return new AskReply(
                result.sessionId(),
                result.reply(),
                result.requestedModel(),
                result.servedModel(),
                result.choiceCount(),
                usage == null ? null : new UsageView(
                        usage.promptTokens(), usage.completionTokens(), usage.totalTokens(), usage.reasoningTokens()),
                result.finishReason(),
                result.reasoningContent(),
                trace == null ? null : new TraceView(
                        trace.url(), trace.requestBody(), trace.responseBody(),
                        trace.httpStatus(), trace.elapsedMillis()),
                result.systemPrompt(),
                result.agentId(),
                result.agentName(),
                result.channelName(),
                result.toolExecutions() == null ? null : result.toolExecutions().stream()
                        .map(e -> new ToolExecView(e.toolName(), e.argumentsJson(), e.result()))
                        .toList(),
                result.timeline() == null ? null : result.timeline().stream()
                        .map(t -> new TimelineView(t.id(), t.parentId(), t.at(), t.phase(), t.title(), t.storage(), t.storageNote(), t.detail()))
                        .toList());
    }

    /** 会话列表（侧栏）：仅该用户的（user_id 过滤）。 */
    @GetMapping("/api/sessions")
    public List<ChatSessionRepository.SessionView> sessions(
            @RequestParam(defaultValue = com.cardinal.agent.chat.domain.model.valueobj.User.LOCAL_ID) String userId) {
        return chatService.listSessions(userId);
    }

    /** 归档会话（软删除：侧栏消失，数据保留，可恢复）。仅归属者可操作。 */
    @DeleteMapping("/api/sessions/{id}")
    public ResponseEntity<Object> archiveSession(@PathVariable String id,
                                                 @RequestParam(defaultValue = com.cardinal.agent.chat.domain.model.valueobj.User.LOCAL_ID) String userId) {
        return chatService.archiveSession(id, userId)
                ? ResponseEntity.ok(Map.of("archived", true, "id", id))
                : ResponseEntity.status(HttpStatus.NOT_FOUND).body(new ErrorMessage("会话不存在: " + id));
    }

    /** 恢复归档会话（仅归属者可操作）。 */
    @PostMapping("/api/sessions/{id}/restore")
    public ResponseEntity<Object> restoreSession(@PathVariable String id,
                                                 @RequestParam(defaultValue = com.cardinal.agent.chat.domain.model.valueobj.User.LOCAL_ID) String userId) {
        return chatService.restoreSession(id, userId)
                ? ResponseEntity.ok(Map.of("archived", false, "id", id))
                : ResponseEntity.status(HttpStatus.NOT_FOUND).body(new ErrorMessage("会话不存在: " + id));
    }

    /** 会话详情：头部 + 全部消息。仅归属者可见（否则 404）。字段名与 AskReply 子集对齐，前端同一套渲染逻辑复用。 */
    @GetMapping("/api/sessions/{id}")
    public ResponseEntity<Object> session(@PathVariable String id,
                                          @RequestParam(defaultValue = com.cardinal.agent.chat.domain.model.valueobj.User.LOCAL_ID) String userId) {
        ChatSessionRepository.SessionDetail detail = chatService.getSession(id, userId);
        if (detail == null) {
            return ResponseEntity.status(HttpStatus.NOT_FOUND).body(new ErrorMessage("会话不存在: " + id));
        }
        List<MessageView> messages = detail.messages().stream().map(this::toMessageView).toList();
        // Map.of 不允许 null 值，projection 为 null（旧数据/读取失败）时直接不放这个 key → 前端不展示高亮
        Map<String, Object> body = new java.util.HashMap<>();
        body.put("sessionId", detail.session().id());
        body.put("title", detail.session().title());
        body.put("createdAt", detail.session().updatedAt().format(FORMATTER));
        body.put("systemPrompt", detail.systemPrompt() == null ? "" : detail.systemPrompt());
        body.put("agentId", detail.session().agentId() == null ? "" : detail.session().agentId());
        body.put("agentName", detail.session().agentName() == null ? "" : detail.session().agentName());
        body.put("messages", messages);
        body.put("projection", chatService.projectionOf(id, userId));
        return ResponseEntity.ok(body);
    }

    /** 会话用量汇总（token 账本读模型，仅归属者可见）。 */
    @GetMapping("/api/sessions/{id}/usage")
    public ResponseEntity<Object> usage(@PathVariable String id,
                                        @RequestParam(defaultValue = com.cardinal.agent.chat.domain.model.valueobj.User.LOCAL_ID) String userId) {
        SessionUsage usage = chatService.sessionUsage(id, userId);
        if (usage == null) {
            return ResponseEntity.status(HttpStatus.NOT_FOUND).body(new ErrorMessage("会话不存在: " + id));
        }
        return ResponseEntity.ok(Map.of(
                "sessionId", id,
                "messages", usage.messageCount(),
                "userMessages", usage.userMessages(),
                "assistantMessages", usage.assistantMessages(),
                "promptTokens", usage.promptTokens() == null ? 0 : usage.promptTokens(),
                "completionTokens", usage.completionTokens() == null ? 0 : usage.completionTokens(),
                "totalTokens", usage.totalTokens() == null ? 0 : usage.totalTokens()));
    }

    // 精确到秒：调用详情抽屉要用 createdAt 反推请求发出时刻（差 elapsedMillis），分钟级精度不够
  private static final DateTimeFormatter FORMATTER = DateTimeFormatter.ofPattern("HH:mm:ss");

    /** 历史消息视图：字段名刻意与 AskReply 子集同名，前端不加第二套渲染逻辑。entryId/parentId 为树坐标（旧数据 null，前端平铺兼容）。 */
    public record MessageView(
            String entryId,
            String parentId,
            String role,
            String content,
            Object params,
            String reasoningContent,
            String requestedModel,
            String servedModel,
            UsageView usage,
            String finishReason,
            TraceView trace,
            String createdAt
    ) {
    }

    private MessageView toMessageView(ChatSessionRepository.MessageRow row) {
        return new MessageView(
                row.entryId(),
                row.parentId(),
                row.role(),
                row.content(),
                parseJson(row.paramsJson()),
                row.reasoning(),
                row.requestedModel(),
                row.servedModel(),
                row.promptTokens() == null ? null : new UsageView(
                        row.promptTokens(), row.completionTokens(), row.totalTokens(), row.reasoningTokens()),
                row.finishReason(),
                restoreTrace(row.traceJson(), row.elapsedMillis()),
                row.createdAt().format(FORMATTER));
    }

    private Object parseJson(String json) {
        if (json == null || json.isBlank()) {
            return null;
        }
        try {
            // Object 而非 Map：params_json 可能是数组（如 assistant 行的工具执行明细 [{...}]），Map 会抛异常返回 null
            return mapper.readValue(json, Object.class);
        } catch (Exception e) {
            return null;
        }
    }

    private TraceView restoreTrace(String traceJson, Integer elapsedMillis) {
        if (traceJson == null || traceJson.isBlank()) {
            return null;
        }
        try {
            LlmCallTrace trace = mapper.readValue(traceJson, LlmCallTrace.class);
            return new TraceView(trace.url(), trace.requestBody(), trace.responseBody(),
                    trace.httpStatus(), elapsedMillis == null ? trace.elapsedMillis() : elapsedMillis);
        } catch (Exception e) {
            return null;
        }
    }

    /** 错误响应体。 */
    record ErrorMessage(String error) {
    }
}
