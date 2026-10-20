package com.study.agent.chat.adapter.llm;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.study.agent.chat.domain.model.ChatMessage;
import com.study.agent.chat.domain.model.ChatRequest;
import com.study.agent.chat.domain.model.ChatResponse;
import com.study.agent.chat.domain.model.LlmCallTrace;
import com.study.agent.chat.domain.model.LlmEndpoint;
import com.study.agent.chat.domain.port.ChatClient;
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
 * 【完成标准】返回的 ChatResponse.trace 与 IDEA 日志中的请求体逐字一致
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
    public ChatResponse complete(ChatRequest request) {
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
            ChatResponse response = parseResponse(responseBody, trace);
            log.info("[llm] 请求完成: 耗时={}ms, finishReason={}, usage={}",
                    elapsedMillis, response.finishReason(), response.usage());
            log.info("[llm] 响应体: {}", responseBody);
            log.debug("[llm] 回复内容: {}", response.message().content());
            return response;
        } catch (IOException e) {
            log.error("[llm] 请求失败(网络/IO), 耗时={}ms, url={}", System.currentTimeMillis() - startMillis, url, e);
            throw new IllegalStateException("调用 LLM 失败(网络/IO): " + url, e);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt(); // 恢复中断标记，不让中断信号丢失
            log.error("[llm] 请求被中断, 耗时={}ms", System.currentTimeMillis() - startMillis, e);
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

    private String buildRequestBodyJson(ChatRequest request) {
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
    private ObjectNode buildRequestBody(ChatRequest request) {
        ObjectNode root = json.createObjectNode();
        root.put(FIELD_MODEL, request.model());

        var messagesNode = root.putArray(FIELD_MESSAGES);
        for (ChatMessage message : request.messages()) {
            ObjectNode messageNode = messagesNode.addObject();
            messageNode.put(FIELD_ROLE, message.role().wire());
            messageNode.put(FIELD_CONTENT, message.content());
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

    private ChatResponse parseResponse(String body, LlmCallTrace trace) {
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
        ChatMessage message = new ChatMessage(
                ChatMessage.Role.fromWire(messageNode.path(FIELD_ROLE).asText(ChatMessage.Role.ASSISTANT.wire())),
                messageNode.path(FIELD_CONTENT).asText(""));

        JsonNode usageNode = root.path(FIELD_USAGE);
        ChatResponse.TokenUsage usage = usageNode.isMissingNode() ? null : new ChatResponse.TokenUsage(
                usageNode.path(FIELD_PROMPT_TOKENS).asInt(-1),
                usageNode.path(FIELD_COMPLETION_TOKENS).asInt(-1),
                usageNode.path(FIELD_TOTAL_TOKENS).asInt(-1),
                extractReasoningTokens(usageNode));

        String finishReason = firstChoice.path(FIELD_FINISH_REASON).isMissingNode()
                ? null
                : firstChoice.path(FIELD_FINISH_REASON).asText(null);

        String reasoningContent = extractReasoning(messageNode);

        String servedModel = root.path(FIELD_MODEL).asText(null);

        return new ChatResponse(message, usage, finishReason, choicesNode.size(), reasoningContent, servedModel, trace);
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
