package com.cardinal.agent.chat.adapter.llm;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.cardinal.agent.chat.domain.model.valueobj.ChatMessage;
import com.cardinal.agent.chat.domain.model.valueobj.LlmCallTrace;
import com.cardinal.agent.chat.domain.model.valueobj.LlmReply;
import com.cardinal.agent.chat.domain.model.valueobj.LlmEndpoint;
import com.cardinal.agent.chat.domain.model.valueobj.LlmRequest;
import com.cardinal.agent.chat.domain.model.valueobj.LlmResponse;
import com.cardinal.agent.chat.domain.model.valueobj.ToolCall;
import com.cardinal.agent.chat.domain.model.entity.ToolDefinition;
import com.cardinal.agent.chat.domain.port.ChatClient;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;

/**
 * ChatClient 第一实现：OpenAI 兼容 /chat/completions 协议（DeepSeek / GLM 等）。
 *
 * 与 TS 版的差异（ADR-0006）：不用官方 SDK，手写 HTTP + JSON 组装/解析，
 * 便于直接观察协议原文——这正是学习目的。Jackson 只在本类出现，不渗入领域层。
 *
 * 【本次目标】学习计划 1-2：支持可调参数，并记录请求/响应原文（ADR-0008）
 * 【完成标准】返回的 LlmReply.trace 与 IDEA 日志中的请求体逐字一致
 *
 * 按开发规范：进入记输入日志、返回记输出日志、全程记耗时、异常记完整堆栈。
 */
public class OpenAiCompatChatClient implements ChatClient {

    private static final Logger log = LoggerFactory.getLogger(OpenAiCompatChatClient.class);

    // ---- 协议常量（消灭魔法值）----
    private static final String PATH_CHAT_COMPLETIONS = "/chat/completions";
    private static final String HEADER_AUTHORIZATION = "Authorization";
    private static final String HEADER_CONTENT_TYPE = "Content-Type";
    private static final String BEARER_PREFIX = "Bearer ";
    private static final String JSON_MEDIA_TYPE = "application/json";
    private static final String FIELD_MODEL = "model";
    private static final String FIELD_MESSAGES = "messages";
    private static final String FIELD_ROLE = "role";
    private static final String FIELD_CONTENT = "content";
    private static final String FIELD_TEMPERATURE = "temperature";
    private static final String FIELD_MAX_TOKENS = "max_tokens";
    private static final String FIELD_TOP_P = "top_p";
    private static final String FIELD_N = "n";
    private static final String FIELD_STOP = "stop";
    private static final String FIELD_PRESENCE_PENALTY = "presence_penalty";
    private static final String FIELD_FREQUENCY_PENALTY = "frequency_penalty";
    private static final String FIELD_SEED = "seed";
    private static final String FIELD_USER = "user";
    private static final String FIELD_CHOICES = "choices";
    private static final String FIELD_MESSAGE = "message";
    private static final String FIELD_FINISH_REASON = "finish_reason";
    // 思考过程字段名：DeepSeek/GLM 用 reasoning_content，部分厂商用 reasoning，两者都兼容
    private static final String FIELD_REASONING_CONTENT = "reasoning_content";
    private static final String FIELD_REASONING = "reasoning";
    private static final String FIELD_USAGE = "usage";
    private static final String FIELD_PROMPT_TOKENS = "prompt_tokens";
    private static final String FIELD_COMPLETION_TOKENS = "completion_tokens";
    private static final String FIELD_TOTAL_TOKENS = "total_tokens";
    private static final String FIELD_COMPLETION_TOKENS_DETAILS = "completion_tokens_details";
    private static final String FIELD_REASONING_TOKENS = "reasoning_tokens";
    // ---- 工具调用（学习计划 3-1）----
    private static final String FIELD_TOOLS = "tools";
    private static final String FIELD_TOOL_CALLS = "tool_calls";
    private static final String FIELD_TOOL_CALL_ID = "tool_call_id";
    private static final String FIELD_TOOL_TYPE = "type";
    private static final String FIELD_FUNCTION = "function";
    private static final String FIELD_PARAMETERS = "parameters";
    private static final String FIELD_NAME = "name";
    private static final String FIELD_ID = "id";
    private static final String FIELD_ARGUMENTS = "arguments";

    /** 日志与异常里的响应体预览长度，避免刷屏。 */
    private static final int PREVIEW_MAX_CHARS = 500;

    private final LlmEndpoint endpoint;
    private final HttpClient httpClient;
    private final ObjectMapper json = new ObjectMapper();

    public OpenAiCompatChatClient(LlmEndpoint endpoint) {
        this.endpoint = endpoint;
        this.httpClient = HttpClient.newBuilder()
                .connectTimeout(Duration.ofSeconds(endpoint.timeoutSeconds()))
                .build();
    }

    @Override
    public LlmReply complete(LlmRequest request) {
        String requestBody = buildRequestBodyJson(request);
        String url = endpoint.baseUrl() + PATH_CHAT_COMPLETIONS;
        log.info("[llm] 请求开始: model={}, messages={}条, temperature={}, topP={}, maxTokens={}, n={}, stop={}, seed={}",
                request.model(), request.messages().size(), request.temperature(), request.topP(),
                request.maxTokens(), request.n(), request.stop(), request.seed());
        log.info("[llm] 请求体: {}", requestBody); // 学习期调试用：线上到底发了什么，一眼可见

        long startMillis = System.currentTimeMillis();
        try {
            HttpResponse<String> httpResponse = httpClient.send(
                    buildHttpRequest(url, requestBody), HttpResponse.BodyHandlers.ofString());
            long elapsedMillis = System.currentTimeMillis() - startMillis;
            String responseBody = httpResponse.body();
            int status = httpResponse.statusCode();

            if (status < 200 || status >= 300) {
                // 完整响应体始终进日志（错误排查的第一手材料），异常里只带预览
                log.error("[llm] 上游返回非 2xx: HTTP {}, 耗时={}ms, body={}", status, elapsedMillis, responseBody);
                throw new IllegalStateException(
                        "LLM 返回非 2xx: HTTP " + status + ", body=" + preview(responseBody));
            }

            LlmCallTrace trace = new LlmCallTrace(url, requestBody, responseBody, status, elapsedMillis);
            LlmReply reply = parseResponse(responseBody, trace);
            log.info("[llm] 请求完成: 耗时={}ms, finishReason={}, usage={}",
                    elapsedMillis, reply.finishReason(), reply.promptTokens());
            log.info("[llm] 响应体: {}", responseBody);
            log.debug("[llm] 回复内容: {}", reply.content());
            return reply;
        } catch (IOException e) {
            log.error("[llm] 请求失败(网络/IO), 耗时={}ms, url={}", System.currentTimeMillis() - startMillis, url, e);
            throw new IllegalStateException("调用 LLM 失败(网络/IO): " + url, e);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt(); // 恢复中断标记，不让中断信号丢失
            log.error("[llm] 请求被中断, 耗时={}ms", System.currentTimeMillis() - startMillis, e);
            throw new IllegalStateException("调用 LLM 被中断", e);
        }
    }

    /**
     * 流式调用：请求体加 stream=true，SSE 逐块解析（delta），逐块回调，终了组装与非流式一致的 LlmReply。
     *
     * 【协议】每个 chunk = data: {choices:[{delta:{...}, finish_reason}], usage?}，以 data: [DONE] 结尾；
     * delta 里 reasoning_content / content 是增量文本，tool_calls 是按 index 增量拼接的片段。
     * 【trace】响应原文无法是单个 JSON——如实存全部原始 data 行拼接（学习项目原则：协议原文可回放）。
     */
    @Override
    public LlmReply completeStream(LlmRequest request, java.util.function.Consumer<LlmDelta> onDelta) {
        String url = endpoint.baseUrl() + PATH_CHAT_COMPLETIONS;
        ObjectNode root = buildRequestBody(request);
        root.put("stream", true);
        // 要 usage 必须显式声明（OpenAI 协议）：不支持该字段的厂商只是忽略，无副作用
        root.putObject("stream_options").put("include_usage", true);
        String requestBody;
        try {
            requestBody = json.writeValueAsString(root);
        } catch (IOException e) {
            throw new IllegalStateException("序列化请求体失败", e);
        }
        log.info("[llm-stream] 请求开始: model={}, messages={}条", request.model(), request.messages().size());

        long startMillis = System.currentTimeMillis();
        try {
            HttpResponse<java.util.stream.Stream<String>> httpResponse = httpClient.send(
                    buildHttpRequest(url, requestBody), HttpResponse.BodyHandlers.ofLines());
            int status = httpResponse.statusCode();
            if (status < 200 || status >= 300) {
                String body = httpResponse.body().reduce("", (a, b) -> a + "\n" + b);
                log.error("[llm-stream] 上游返回非 2xx: HTTP {}, body={}", status, body);
                throw new IllegalStateException("LLM 返回非 2xx: HTTP " + status + ", body=" + preview(body));
            }

            StringBuilder content = new StringBuilder();
            StringBuilder reasoning = new StringBuilder();
            StringBuilder rawChunks = new StringBuilder();
            java.util.Map<Integer, StringBuilder> callArgs = new java.util.LinkedHashMap<>();
            java.util.Map<Integer, String> callIds = new java.util.LinkedHashMap<>();
            java.util.Map<Integer, String> callNames = new java.util.LinkedHashMap<>();
            String finishReason = null;
            String servedModel = null;
            Integer promptTokens = null, completionTokens = null, totalTokens = null, reasoningTokens = null;

            var it = httpResponse.body().iterator();
            while (it.hasNext()) {
                String line = it.next().strip();
                if (line.isEmpty() || !line.startsWith("data:")) {
                    continue; // SSE 注释/空行跳过
                }
                String payload = line.substring(5).strip();
                if ("[DONE]".equals(payload)) {
                    rawChunks.append("data: [DONE]");
                    break;
                }
                rawChunks.append(line).append('\n');
                JsonNode chunk = json.readTree(payload);
                if (servedModel == null) {
                    servedModel = chunk.path(FIELD_MODEL).asText(null);
                }
                JsonNode choice = chunk.path(FIELD_CHOICES).path(0);
                if (!choice.isMissingNode()) {
                    JsonNode delta = choice.path("delta");
                    JsonNode reasoningNode = delta.path(FIELD_REASONING_CONTENT);
                    if (reasoningNode.isTextual() && !reasoningNode.asText().isEmpty()) {
                        reasoning.append(reasoningNode.asText());
                        onDelta.accept(new LlmDelta("reasoning", reasoningNode.asText()));
                    }
                    JsonNode contentNode = delta.path(FIELD_CONTENT);
                    if (contentNode.isTextual() && !contentNode.asText().isEmpty()) {
                        content.append(contentNode.asText());
                        onDelta.accept(new LlmDelta("content", contentNode.asText()));
                    }
                    // tool_calls 增量：按 index 拼 arguments（id/name 只在首块出现）
                    for (JsonNode tc : delta.path(FIELD_TOOL_CALLS)) {
                        int idx = tc.path("index").asInt(0);
                        if (tc.hasNonNull(FIELD_ID)) {
                            callIds.putIfAbsent(idx, tc.path(FIELD_ID).asText());
                        }
                        JsonNode fn = tc.path(FIELD_FUNCTION);
                        if (fn.hasNonNull(FIELD_NAME)) {
                            callNames.putIfAbsent(idx, fn.path(FIELD_NAME).asText());
                        }
                        if (fn.hasNonNull(FIELD_ARGUMENTS)) {
                            callArgs.computeIfAbsent(idx, k -> new StringBuilder()).append(fn.path(FIELD_ARGUMENTS).asText());
                        }
                    }
                    if (choice.hasNonNull(FIELD_FINISH_REASON)) {
                        finishReason = choice.path(FIELD_FINISH_REASON).asText();
                    }
                }
                JsonNode usageNode = chunk.path(FIELD_USAGE);
                if (usageNode.isObject()) {
                    promptTokens = intOrNull(usageNode.path(FIELD_PROMPT_TOKENS));
                    completionTokens = intOrNull(usageNode.path(FIELD_COMPLETION_TOKENS));
                    totalTokens = intOrNull(usageNode.path(FIELD_TOTAL_TOKENS));
                    reasoningTokens = usageNode.isMissingNode() ? null : extractReasoningTokens(usageNode);
                }
            }
            long elapsedMillis = System.currentTimeMillis() - startMillis;

            // 组装与非流式一致的产出
            java.util.List<ToolCall> calls = callIds.isEmpty() ? null : callIds.entrySet().stream()
                    .map(e -> new ToolCall(e.getValue(),
                            callNames.getOrDefault(e.getKey(), ""),
                            callArgs.containsKey(e.getKey()) ? callArgs.get(e.getKey()).toString() : ""))
                    .toList();
            String contentStr = content.isEmpty() ? null : content.toString();
            String reasoningStr = reasoning.isEmpty() ? null : reasoning.toString();
            LlmResponse response = calls != null
                    ? new LlmResponse.ToolCallRequest(calls)
                    : new LlmResponse.TextAnswer(contentStr, reasoningStr);
            LlmCallTrace trace = new LlmCallTrace(url, requestBody, rawChunks.toString(), status, elapsedMillis);
            LlmReply reply = new LlmReply(response, finishReason, 1, servedModel,
                    promptTokens, completionTokens, totalTokens, reasoningTokens, trace);
            log.info("[llm-stream] 完成: 耗时={}ms, finishReason={}, content={}字, reasoning={}字, toolCalls={}个",
                    elapsedMillis, finishReason,
                    contentStr == null ? 0 : contentStr.length(),
                    reasoningStr == null ? 0 : reasoningStr.length(),
                    calls == null ? 0 : calls.size());
            return reply;
        } catch (IOException e) {
            log.error("[llm-stream] 请求失败(网络/IO), 耗时={}ms, url={}", System.currentTimeMillis() - startMillis, url, e);
            throw new IllegalStateException("调用 LLM 失败(网络/IO): " + url, e);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("调用 LLM 被中断", e);
        }
    }

    // ---------- 请求组装 ----------

    private HttpRequest buildHttpRequest(String url, String requestBody) {
        return HttpRequest.newBuilder()
                .uri(URI.create(url))
                .timeout(Duration.ofSeconds(endpoint.timeoutSeconds()))
                .header(HEADER_CONTENT_TYPE, JSON_MEDIA_TYPE)
                .header(HEADER_AUTHORIZATION, BEARER_PREFIX + endpoint.apiKey())
                .POST(HttpRequest.BodyPublishers.ofString(requestBody))
                .build();
    }

    private String buildRequestBodyJson(LlmRequest request) {
        try {
            return json.writeValueAsString(buildRequestBody(request));
        } catch (IOException e) { // 对纯节点序列化实际不会抛，仅为编译签名兜底
            throw new IllegalStateException("序列化请求体失败", e);
        }
    }

    /**
     * 按 OpenAI 兼容协议组装请求体 JSON。
     * 原则：值为 null 的字段一律不写——让上游用默认值，而不是我们猜默认值。
     */
    private ObjectNode buildRequestBody(LlmRequest request) {
        ObjectNode root = json.createObjectNode();
        root.put(FIELD_MODEL, request.model());

        var messagesNode = root.putArray(FIELD_MESSAGES);
        for (ChatMessage message : request.messages()) {
            ObjectNode messageNode = messagesNode.addObject();
            messageNode.put(FIELD_ROLE, message.role().wire());
            // content 为 null（assistant 只点单不说话）时写 JSON null，协议合法
            messageNode.put(FIELD_CONTENT, message.content());
            // role=tool 的结果回填：必须带 tool_call_id，与被回填的调用一一对应
            if (message.toolCallId() != null) {
                messageNode.put(FIELD_TOOL_CALL_ID, message.toolCallId());
            }
            // assistant 发起的工具调用原样回传：模型要看到"自己说过要调工具"
            if (message.toolCalls() != null && !message.toolCalls().isEmpty()) {
                var callsNode = messageNode.putArray(FIELD_TOOL_CALLS);
                for (ToolCall call : message.toolCalls()) {
                    ObjectNode callNode = callsNode.addObject();
                    callNode.put(FIELD_ID, call.id());
                    callNode.put(FIELD_TOOL_TYPE, "function");
                    ObjectNode fnNode = callNode.putObject(FIELD_FUNCTION);
                    fnNode.put(FIELD_NAME, call.name());
                    fnNode.put(FIELD_ARGUMENTS, call.argumentsJson());
                }
            }
        }
        // tools：功能说明书数组（null/空 = 不带，模型自然不会发起工具调用）
        if (request.tools() != null && !request.tools().isEmpty()) {
            var toolsNode = root.putArray(FIELD_TOOLS);
            for (ToolDefinition tool : request.tools()) {
                ObjectNode toolNode = toolsNode.addObject();
                toolNode.put(FIELD_TOOL_TYPE, "function");
                ObjectNode fnNode = toolNode.putObject(FIELD_FUNCTION);
                fnNode.put(FIELD_NAME, tool.name());
                fnNode.put("description", tool.description());
                // parametersJson 是 JSON Schema 原文（领域层不透明文本），这里解析嵌入
                fnNode.set(FIELD_PARAMETERS, parseTree(tool.parametersJson()));
            }
        }

        if (request.temperature() != null) {
            root.put(FIELD_TEMPERATURE, request.temperature());
        }
        if (request.maxTokens() != null) {
            root.put(FIELD_MAX_TOKENS, request.maxTokens());
        }
        if (request.topP() != null) {
            root.put(FIELD_TOP_P, request.topP());
        }
        if (request.n() != null) {
            root.put(FIELD_N, request.n());
        }
        if (request.stop() != null && !request.stop().isEmpty()) {
            var stopNode = root.putArray(FIELD_STOP);
            request.stop().forEach(stopNode::add);
        }
        if (request.presencePenalty() != null) {
            root.put(FIELD_PRESENCE_PENALTY, request.presencePenalty());
        }
        if (request.frequencyPenalty() != null) {
            root.put(FIELD_FREQUENCY_PENALTY, request.frequencyPenalty());
        }
        if (request.seed() != null) {
            root.put(FIELD_SEED, request.seed());
        }
        if (request.user() != null && !request.user().isBlank()) {
            root.put(FIELD_USER, request.user());
        }
        return root;
    }

    // ---------- 响应解析 ----------

    private LlmReply parseResponse(String body, LlmCallTrace trace) {
        JsonNode root;
        try {
            root = json.readTree(body);
        } catch (IOException e) {
            throw new IllegalStateException("解析 LLM 响应失败, body=" + preview(body), e);
        }

        JsonNode choicesNode = root.path(FIELD_CHOICES);
        JsonNode firstChoice = choicesNode.path(0);
        if (firstChoice.isMissingNode()) {
            throw new IllegalStateException("LLM 响应缺少 choices[0], body=" + preview(body));
        }
        JsonNode messageNode = firstChoice.path(FIELD_MESSAGE);
        // content 在 tool_calls 场景下协议上为 JSON null：NullNode.asText() 会返回字面量 "null"，必须显式判空
        JsonNode contentNode = messageNode.path(FIELD_CONTENT);
        String content = contentNode.isMissingNode() || contentNode.isNull() ? null : contentNode.asText("");

        // 返回两类：有点单 → ToolCallRequest；没点单 → TextAnswer（思考过程跟正文走）
        java.util.List<ToolCall> calls = parseToolCalls(messageNode);
        LlmResponse response = calls == null
                ? new LlmResponse.TextAnswer(content, extractReasoning(messageNode))
                : new LlmResponse.ToolCallRequest(calls);

        JsonNode usageNode = root.path(FIELD_USAGE);
        Integer promptTokens = usageNode.isMissingNode() ? null : intOrNull(usageNode.path(FIELD_PROMPT_TOKENS));
        Integer completionTokens = usageNode.isMissingNode() ? null : intOrNull(usageNode.path(FIELD_COMPLETION_TOKENS));
        Integer totalTokens = usageNode.isMissingNode() ? null : intOrNull(usageNode.path(FIELD_TOTAL_TOKENS));
        Integer reasoningTokens = usageNode.isMissingNode() ? null : extractReasoningTokens(usageNode);

        String finishReason = firstChoice.path(FIELD_FINISH_REASON).isMissingNode()
                ? null
                : firstChoice.path(FIELD_FINISH_REASON).asText(null);

        String servedModel = root.path(FIELD_MODEL).asText(null);

        return new LlmReply(response, finishReason, choicesNode.size(), servedModel,
                promptTokens, completionTokens, totalTokens, reasoningTokens, trace);
    }

    /** token 数 → Integer；字段缺失/负值（厂商未提供）返回 null，不能当成 0。 */
    private static Integer intOrNull(JsonNode node) {
        return node.isMissingNode() || node.isNull() || node.asInt(-1) < 0 ? null : node.asInt();
    }

    /** 解析模型的工具点单列表；无 tool_calls 时返回 null（与字段缺失区分开的是 isEmpty 判断，调用方自己处理）。 */
    private static java.util.List<ToolCall> parseToolCalls(JsonNode messageNode) {
        JsonNode callsNode = messageNode.path(FIELD_TOOL_CALLS);
        if (!callsNode.isArray() || callsNode.isEmpty()) {
            return null;
        }
        java.util.List<ToolCall> calls = new java.util.ArrayList<>();
        for (JsonNode callNode : callsNode) {
            JsonNode fnNode = callNode.path(FIELD_FUNCTION);
            calls.add(new ToolCall(
                    callNode.path(FIELD_ID).asText(null),
                    fnNode.path(FIELD_NAME).asText(""),
                    fnNode.path(FIELD_ARGUMENTS).asText("")));
        }
        return calls;
    }

    /** JSON 原文 → Jackson 树（schema/参数原文嵌入请求体用）；解析失败说明我们自己写错了，直接失败而不是静默吞。 */
    private JsonNode parseTree(String raw) {
        try {
            return json.readTree(raw);
        } catch (IOException e) {
            throw new IllegalStateException("JSON 原文无法解析: " + e.getMessage(), e);
        }
    }

    /** 取思考 token 数；非推理模型或厂商未提供明细时返回 null（不能当成 0）。 */
    private static Integer extractReasoningTokens(JsonNode usageNode) {
        JsonNode node = usageNode.path(FIELD_COMPLETION_TOKENS_DETAILS).path(FIELD_REASONING_TOKENS);
        return node.isMissingNode() || node.isNull() ? null : node.asInt(0);
    }

    /** 取推理模型的思考过程；不同厂商字段名不同，两个都试；都没有返回 null。 */
    private static String extractReasoning(JsonNode messageNode) {
        for (String field : new String[]{FIELD_REASONING_CONTENT, FIELD_REASONING}) {
            JsonNode node = messageNode.path(field);
            if (!node.isMissingNode() && !node.asText("").isBlank()) {
                return node.asText();
            }
        }
        return null;
    }

    /** 错误信息里只带响应前 500 字符，避免刷屏。 */
    private static String preview(String body) {
        if (body == null) {
            return "null";
        }
        return body.length() <= PREVIEW_MAX_CHARS ? body : body.substring(0, PREVIEW_MAX_CHARS) + "...(截断)";
    }
}
