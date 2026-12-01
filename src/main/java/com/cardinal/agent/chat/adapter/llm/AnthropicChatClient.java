package com.cardinal.agent.chat.adapter.llm;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.cardinal.agent.chat.domain.model.valueobj.ChatMessage;
import com.cardinal.agent.chat.domain.model.valueobj.LlmCallTrace;
import com.cardinal.agent.chat.domain.model.valueobj.LlmEndpoint;
import com.cardinal.agent.chat.domain.model.valueobj.LlmReply;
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
import java.util.ArrayList;
import java.util.List;

/**
 * ChatClient 第二实现：Anthropic Messages 协议（Claude / 各家 anthropic 兼容端点）。
 *
 * 【为什么手写第二个协议实现】这是防腐层（ACL）的实证课：Anthropic 与 OpenAI 兼容协议
 * 的差异全部关在本类，领域层（LlmRequest/LlmReply/ChatMessage）零改动——
 * 协议中立正是当初把它们建成领域值对象的回报。两个实现并存也证明 Port/Adapter 的价值：
 * 换协议 = 装配根换一个 Bean，业务代码一行不动。
 *
 * 【协议差异对照】（与 OpenAiCompatChatClient 逐项对应）
 * | 差异点       | OpenAI 兼容                    | Anthropic                          |
 * | 端点         | POST /chat/completions         | POST /v1/messages                  |
 * | 认证         | Authorization: Bearer          | x-api-key + anthropic-version 头   |
 * | 人设         | messages 里 role=system        | 顶层 system 字段（抽取）            |
 * | 工具说明书   | {type:function,function:{...}} | {name,description,input_schema}    |
 * | 模型点单     | message.tool_calls（参数=字符串）| content blocks tool_use（参数=对象）|
 * | 结果回填     | role=tool 消息（一条一结果）     | user 消息的 tool_result blocks（可合并）|
 * | 停止原因     | stop/tool_calls/length         | end_turn/tool_use/max_tokens/stop_sequence |
 * | max_tokens   | 可选                           | 必填（缺省补 4096）                 |
 * | 思考过程     | reasoning_content 字段          | thinking content block             |
 * | 候选数       | n（可多路）                     | 无 n（恒 1）                       |
 *
 * Jackson 只在本类出现，不渗入领域层（与 OpenAI 实现同一纪律）。
 */
public class AnthropicChatClient implements ChatClient {

    private static final Logger log = LoggerFactory.getLogger(AnthropicChatClient.class);

    // ---- 协议常量 ----
    private static final String PATH_MESSAGES = "/v1/messages";
    private static final String HEADER_X_API_KEY = "x-api-key";
    private static final String HEADER_ANTHROPIC_VERSION = "anthropic-version";
    private static final String HEADER_CONTENT_TYPE = "Content-Type";
    private static final String ANTHROPIC_VERSION = "2023-06-01";
    private static final String JSON_MEDIA_TYPE = "application/json";

    private static final String FIELD_MODEL = "model";
    private static final String FIELD_MAX_TOKENS = "max_tokens";
    private static final String FIELD_SYSTEM = "system";
    private static final String FIELD_MESSAGES = "messages";
    private static final String FIELD_ROLE = "role";
    private static final String FIELD_CONTENT = "content";
    private static final String FIELD_TEMPERATURE = "temperature";
    private static final String FIELD_TOP_P = "top_p";
    private static final String FIELD_STOP_SEQUENCES = "stop_sequences";
    private static final String FIELD_TOOLS = "tools";
    private static final String FIELD_INPUT_SCHEMA = "input_schema";
    private static final String FIELD_NAME = "name";
    private static final String FIELD_DESCRIPTION = "description";
    private static final String FIELD_ID = "id";
    private static final String FIELD_INPUT = "input";
    private static final String FIELD_TYPE = "type";
    private static final String FIELD_TEXT = "text";
    private static final String FIELD_TOOL_USE = "tool_use";
    private static final String FIELD_TOOL_RESULT = "tool_result";
    private static final String FIELD_TOOL_USE_ID = "tool_use_id";
    private static final String FIELD_STOP_REASON = "stop_reason";
    private static final String FIELD_USAGE = "usage";
    private static final String FIELD_INPUT_TOKENS = "input_tokens";
    private static final String FIELD_OUTPUT_TOKENS = "output_tokens";

    /** Anthropic 协议 max_tokens 必填；领域层允许 null（OpenAI 语义），这里补协议默认。 */
    private static final int DEFAULT_MAX_TOKENS = 4096;
    /** 日志与异常里的响应体预览长度。 */
    private static final int PREVIEW_MAX_CHARS = 500;

    private final LlmEndpoint endpoint;
    private final HttpClient httpClient;
    private final ObjectMapper json = new ObjectMapper();

    public AnthropicChatClient(LlmEndpoint endpoint) {
        this.endpoint = endpoint;
        this.httpClient = HttpClient.newBuilder()
                .connectTimeout(Duration.ofSeconds(endpoint.timeoutSeconds()))
                .build();
    }

    @Override
    public LlmReply complete(LlmRequest request) {
        String requestBody = buildRequestBodyJson(request);
        String url = endpoint.baseUrl() + PATH_MESSAGES;
        log.info("[llm:anthropic] 请求开始: model={}, messages={}条, temperature={}, topP={}, maxTokens={}",
                request.model(), request.messages().size(), request.temperature(),
                request.topP(), request.maxTokens());
        log.info("[llm:anthropic] 请求体: {}", requestBody); // 学习期调试：协议翻译结果一眼可见

        long startMillis = System.currentTimeMillis();
        try {
            HttpResponse<String> httpResponse = httpClient.send(
                    buildHttpRequest(url, requestBody), HttpResponse.BodyHandlers.ofString());
            long elapsedMillis = System.currentTimeMillis() - startMillis;
            String responseBody = httpResponse.body();
            int status = httpResponse.statusCode();

            if (status < 200 || status >= 300) {
                log.error("[llm:anthropic] 上游返回非 2xx: HTTP {}, 耗时={}ms, body={}", status, elapsedMillis, responseBody);
                throw new IllegalStateException(
                        "LLM 返回非 2xx: HTTP " + status + ", body=" + preview(responseBody));
            }

            LlmCallTrace trace = new LlmCallTrace(url, requestBody, responseBody, status, elapsedMillis);
            LlmReply reply = parseResponse(responseBody, trace);
            log.info("[llm:anthropic] 请求完成: 耗时={}ms, finishReason={}, usage={}",
                    elapsedMillis, reply.finishReason(), reply.promptTokens());
            return reply;
        } catch (IOException e) {
            log.error("[llm:anthropic] 请求失败(网络/IO), 耗时={}ms, url={}", System.currentTimeMillis() - startMillis, url, e);
            throw new IllegalStateException("调用 LLM 失败(网络/IO): " + url, e);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            log.error("[llm:anthropic] 请求被中断, 耗时={}ms", System.currentTimeMillis() - startMillis, e);
            throw new IllegalStateException("调用 LLM 被中断", e);
        }
    }

    // ---------- 请求组装 ----------

    private HttpRequest buildHttpRequest(String url, String requestBody) {
        return HttpRequest.newBuilder()
                .uri(URI.create(url))
                .timeout(Duration.ofSeconds(endpoint.timeoutSeconds()))
                .header(HEADER_CONTENT_TYPE, JSON_MEDIA_TYPE)
                .header(HEADER_X_API_KEY, endpoint.apiKey())
                .header(HEADER_ANTHROPIC_VERSION, ANTHROPIC_VERSION)
                .POST(HttpRequest.BodyPublishers.ofString(requestBody))
                .build();
    }

    private String buildRequestBodyJson(LlmRequest request) {
        try {
            return json.writeValueAsString(buildRequestBody(request));
        } catch (IOException e) {
            throw new IllegalStateException("序列化请求体失败", e);
        }
    }

    /**
     * 按 Anthropic Messages 协议组装请求体。
     * 三处结构性翻译：system 抽取 / tool_calls→tool_use blocks / role=tool→tool_result 合并进 user。
     */
    private ObjectNode buildRequestBody(LlmRequest request) {
        ObjectNode root = json.createObjectNode();
        root.put(FIELD_MODEL, request.model());
        // 协议必填：领域层 null（OpenAI 可选语义）→ 这里补默认，不让协议缺口漏到上游
        root.put(FIELD_MAX_TOKENS, request.maxTokens() != null ? request.maxTokens() : DEFAULT_MAX_TOKENS);

        // system 抽取：领域消息里的 SYSTEM（可能多条，Anthropic 支持数组；这里合并为一段文本最简）
        String system = extractSystem(request.messages());
        if (system != null) {
            root.put(FIELD_SYSTEM, system);
        }

        // messages：只有 user/assistant；连续的 role=tool 结果合并为一条 user 的 tool_result blocks
        ArrayNode messagesNode = root.putArray(FIELD_MESSAGES);
        List<ObjectNode> pendingToolResults = new ArrayList<>();
        for (ChatMessage message : request.messages()) {
            switch (message.role()) {
                case SYSTEM -> { /* 已抽取到顶层 system */ }
                case USER -> {
                    flushToolResults(messagesNode, pendingToolResults);
                    messagesNode.addObject()
                            .put(FIELD_ROLE, "user")
                            .put(FIELD_CONTENT, message.content() == null ? "" : message.content());
                }
                case ASSISTANT -> {
                    flushToolResults(messagesNode, pendingToolResults);
                    messagesNode.add(assistantMessage(message));
                }
                case TOOL -> pendingToolResults.add(toolResultBlock(message));
            }
        }
        flushToolResults(messagesNode, pendingToolResults); // 尾部残留（防御：TOOL 是最后一条时）

        // tools：{name, description, input_schema}——schema 是领域层不透明文本，解析嵌入
        if (request.tools() != null && !request.tools().isEmpty()) {
            ArrayNode toolsNode = root.putArray(FIELD_TOOLS);
            for (ToolDefinition tool : request.tools()) {
                ObjectNode toolNode = toolsNode.addObject();
                toolNode.put(FIELD_NAME, tool.name());
                toolNode.put(FIELD_DESCRIPTION, tool.description());
                toolNode.set(FIELD_INPUT_SCHEMA, parseTree(tool.parametersJson()));
            }
        }

        // 标量参数：两边同名的直通；Anthropic 没有的（n/seed/penalties/user）不发送也不报错——
        // 领域请求是"协议中立的意图"，各 adapter 只翻译自己协议支持的部分（能力差异是常态）
        if (request.temperature() != null) {
            root.put(FIELD_TEMPERATURE, request.temperature());
        }
        if (request.topP() != null) {
            root.put(FIELD_TOP_P, request.topP());
        }
        if (request.stop() != null && !request.stop().isEmpty()) {
            ArrayNode stopNode = root.putArray(FIELD_STOP_SEQUENCES);
            request.stop().forEach(stopNode::add);
        }
        return root;
    }

    /** SYSTEM 消息抽取合并（多条时换行拼接——Anthropic 顶层 system 是单段文本的最简形态）。 */
    private static String extractSystem(List<ChatMessage> messages) {
        StringBuilder sb = new StringBuilder();
        for (ChatMessage message : messages) {
            if (message.role() == ChatMessage.Role.SYSTEM && message.content() != null && !message.content().isBlank()) {
                if (!sb.isEmpty()) {
                    sb.append('\n');
                }
                sb.append(message.content());
            }
        }
        return sb.isEmpty() ? null : sb.toString();
    }

    /**
     * assistant 消息：纯文本用字符串简写；有点单时用 content blocks（text + tool_use）。
     * 关键翻译：ToolCall.argumentsJson 是字符串（OpenAI 语义），Anthropic 的 input 是 JSON 对象——
     * 字符串在这里解析成对象嵌入，方向与 OpenAI 实现的"原样字符串"相反。
     */
    private ObjectNode assistantMessage(ChatMessage message) {
        ObjectNode node = json.createObjectNode();
        node.put(FIELD_ROLE, "assistant");
        boolean hasCalls = message.toolCalls() != null && !message.toolCalls().isEmpty();
        if (!hasCalls) {
            node.put(FIELD_CONTENT, message.content() == null ? "" : message.content());
            return node;
        }
        ArrayNode contentNode = node.putArray(FIELD_CONTENT);
        if (message.content() != null && !message.content().isEmpty()) {
            contentNode.addObject().put(FIELD_TYPE, "text").put(FIELD_TEXT, message.content());
        }
        for (ToolCall call : message.toolCalls()) {
            ObjectNode block = contentNode.addObject();
            block.put(FIELD_TYPE, FIELD_TOOL_USE);
            block.put(FIELD_ID, call.id());
            block.put(FIELD_NAME, call.name());
            block.set(FIELD_INPUT, parseTree(call.argumentsJson()));
        }
        return node;
    }

    /** role=tool 结果 → tool_result block（暂存缓冲，flush 时归入一条 user 消息）。 */
    private ObjectNode toolResultBlock(ChatMessage message) {
        ObjectNode block = json.createObjectNode();
        block.put(FIELD_TYPE, FIELD_TOOL_RESULT);
        block.put(FIELD_TOOL_USE_ID, message.toolCallId());
        block.put(FIELD_CONTENT, message.content() == null ? "" : message.content());
        return block;
    }

    /**
     * 把缓冲的 tool_result blocks flush 成一条 user 消息。
     * 为什么合并：Anthropic 协议要求 tool_result 紧跟在带 tool_use 的 assistant 消息之后的
     * user 消息里；模型一次点 N 单时，OpenAI 回 N 条 role=tool，Anthropic 必须是 1 条 user 带 N 个 block。
     */
    private static void flushToolResults(ArrayNode messagesNode, List<ObjectNode> pending) {
        if (pending.isEmpty()) {
            return;
        }
        ObjectNode user = messagesNode.addObject();
        user.put(FIELD_ROLE, "user");
        ArrayNode contentNode = user.putArray(FIELD_CONTENT);
        pending.forEach(contentNode::add);
        pending.clear();
    }

    // ---------- 响应解析 ----------

    private LlmReply parseResponse(String body, LlmCallTrace trace) {
        JsonNode root;
        try {
            root = json.readTree(body);
        } catch (IOException e) {
            throw new IllegalStateException("解析 LLM 响应失败, body=" + preview(body), e);
        }

        // content blocks：text 聚合为回复文本；tool_use 还原为 ToolCall（input 对象→字符串，领域语义）；
        // thinking block 是 Anthropic 扩展思考，对应 OpenAI 语义的 reasoningContent
        String content = null;
        String reasoning = null;
        List<ToolCall> calls = new ArrayList<>();
        for (JsonNode block : root.path(FIELD_CONTENT)) {
            switch (block.path(FIELD_TYPE).asText("")) {
                case "text" -> {
                    String text = block.path(FIELD_TEXT).asText("");
                    if (!text.isBlank()) {
                        content = content == null ? text : content + text;
                    }
                }
                case "thinking" -> reasoning = block.path("thinking").asText(null);
                case FIELD_TOOL_USE -> calls.add(new ToolCall(
                        block.path(FIELD_ID).asText(null),
                        block.path(FIELD_NAME).asText(""),
                        block.path(FIELD_INPUT).toString()));
                default -> { /* 未知 block 类型：忽略不炸（协议演进向前兼容） */ }
            }
        }

        // 返回两类：有点单 → ToolCallRequest；没点单 → TextAnswer（thinking block 跟正文走）
        LlmResponse response = calls.isEmpty()
                ? new LlmResponse.TextAnswer(content, reasoning)
                : new LlmResponse.ToolCallRequest(calls);

        JsonNode usageNode = root.path(FIELD_USAGE);
        Integer promptTokens = usageNode.isMissingNode() ? null : usageNode.path(FIELD_INPUT_TOKENS).asInt(-1);
        Integer outputTokens = usageNode.isMissingNode() ? null : usageNode.path(FIELD_OUTPUT_TOKENS).asInt(-1);

        // stop_reason → OpenAI 语义（领域/前端按 stop/tool_calls/length 理解，映射表是翻译层的职责）
        String stopReason = mapStopReason(root.path(FIELD_STOP_REASON).asText(null));

        return new LlmReply(response, stopReason, 1,
                root.path(FIELD_MODEL).asText(null),
                promptTokens, outputTokens,
                promptTokens == null || outputTokens == null ? null : promptTokens + outputTokens,
                null, trace);
    }

    /** Anthropic stop_reason → OpenAI finish_reason 语义（领域层与前端只认后者）。 */
    private static String mapStopReason(String stopReason) {
        if (stopReason == null) {
            return null;
        }
        return switch (stopReason) {
            case "end_turn", "stop_sequence" -> "stop";
            case "tool_use" -> "tool_calls";
            case "max_tokens" -> "length";
            case "refusal" -> "content_filter";
            default -> stopReason; // 未知值原样透传（协议演进时不静默吞）
        };
    }

    /** JSON 原文 → Jackson 树；解析失败说明我们自己写错了，直接失败而不是静默吞。 */
    private JsonNode parseTree(String raw) {
        try {
            return json.readTree(raw);
        } catch (IOException e) {
            throw new IllegalStateException("JSON 原文无法解析: " + e.getMessage(), e);
        }
    }

    /** 错误信息里只带响应前 500 字符，避免刷屏。 */
    private static String preview(String body) {
        if (body == null) {
            return "null";
        }
        return body.length() <= PREVIEW_MAX_CHARS ? body : body.substring(0, PREVIEW_MAX_CHARS) + "...(截断)";
    }
}
