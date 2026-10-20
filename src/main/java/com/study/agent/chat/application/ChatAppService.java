package com.study.agent.chat.application;

import com.study.agent.infra.LlmProperties;
import com.study.agent.chat.domain.port.ChatClient;
import com.study.agent.chat.domain.model.ChatMessage;
import com.study.agent.chat.domain.model.ChatRequest;
import com.study.agent.chat.domain.model.ChatResponse;
import com.study.agent.chat.domain.model.LlmCallTrace;
import com.study.agent.chat.domain.port.ChatSessionRepository;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

import java.util.List;

/**
 * 单轮对话服务：组装消息（system 设人设 + user 放问题）→ 调 ChatClient Port → 返回完整结果。
 *
 * 【本次目标】学习计划 1-2：允许上层覆盖采样参数，并把 trace/usage/finishReason 带出去（ADR-0008）
 * 【完成标准】界面改参数后，实际请求体随之变化（见 OpenAiCompatChatClient 日志）
 * 【里程碑】需求.md 目标 1「单轮对话」；目标 8 时本类演进为 agent loop。
 */
@Service
public class ChatAppService {

    private static final Logger log = LoggerFactory.getLogger(ChatAppService.class);

    // ---- 常量（消灭魔法值）：改这里即可验证"system prompt 改变人设"的完成标准 ----
    public static final String DEFAULT_SYSTEM_PROMPT = "你是一个简洁的中文技术助手，每次回答不超过三句话。";

    private final ChatClient chatClient; // 只依赖 Port，不依赖实现
    private final LlmProperties properties;
    private final ChatSessionRepository store;
    private final com.fasterxml.jackson.databind.ObjectMapper mapper;

    public ChatAppService(ChatClient chatClient, LlmProperties properties,
                       ChatSessionRepository store, com.fasterxml.jackson.databind.ObjectMapper mapper) {
        this.chatClient = chatClient;
        this.properties = properties;
        this.store = store;
        this.mapper = mapper;
    }

    /**
     * 可调参数（null 表示用默认：模型/人设取配置，采样参数不传给上游）。
     * 与 {@link com.study.agent.interfaces.ChatController.AskRequest} 字段一一对应，含义见那里的逐字段注释。
     * 单独建模而不是直接塞 10 个方法参数，避免签名爆炸。
     */
    public record AskOptions(
            String model,
            String systemPrompt,
            Double temperature,
            Double topP,
            Integer maxTokens,
            Integer n,
            List<String> stop,
            Double presencePenalty,
            Double frequencyPenalty,
            Long seed
    ) {
        /** 全部默认：等价于旧版 ask(message) 的行为。 */
        public static AskOptions defaults() {
            return new AskOptions(null, null, null, null, null, null, null, null, null, null);
        }
    }

    /** 一次提问的完整结果：文本 + 用量 + 终止原因 + 思考过程 + 模型 + 协议原文。 */
    public record AskResult(
            String sessionId,
            String reply,
            String requestedModel,
            String servedModel,
            Integer choiceCount,
            ChatResponse.TokenUsage usage,
            String finishReason,
            String reasoningContent,
            LlmCallTrace trace
    ) {
    }

    /** 旧签名保留：一次性调用，不入库（CLI 模式用）。 */
    public AskResult ask(String userInput) {
        return doAsk(userInput, AskOptions.defaults());
    }

    /** 不入库的单次调用（保留旧签名）。 */
    public AskResult ask(String userInput, AskOptions options) {
        return doAsk(userInput, options);
    }

    /**
     * 入库的会话式调用（Web 用）：sessionId 空 → 新建会话（标题=首句）。
     * 与 {@link #doAsk} 分开：CLI 一次性问答不应在数据库留会话。
     * 保存失败不挼住对话：回复照常返回，错误进日志（存储故障不该让消息丢在界面上）。
     */
    public AskResult askInSession(String userInput, AskOptions options, String sessionId) {
        String sid = sessionId == null || sessionId.isBlank()
                ? store.createSession(userInput)
                : sessionId;
        log.info("[chat] 提问: {}, 参数: model={}, temperature={}, topP={}, maxTokens={}, n={}, stop={}, seed={}",
                userInput, options.model(), options.temperature(), options.topP(), options.maxTokens(), options.n(),
                options.stop(), options.seed());
        try {
            store.appendUserMessage(sid, userInput, options);
        } catch (Exception e) {
            log.error("[store] 保存用户消息失败 sessionId={}", sid, e);
        }
        AskResult result = doAsk(userInput, options);
        saveAssistantTurn(sid, result);
        return new AskResult(
                sid,
                result.reply(),
                result.requestedModel(),
                result.servedModel(),
                result.choiceCount(),
                result.usage(),
                result.finishReason(),
                result.reasoningContent(),
                result.trace());
    }

    /** 纯调用：不碰存储。返回的 AskResult.sessionId 恒为 null。 */
    private AskResult doAsk(String userInput, AskOptions options) {
        String model = isBlank(options.model()) ? properties.model() : options.model();
        String systemPrompt = isBlank(options.systemPrompt()) ? DEFAULT_SYSTEM_PROMPT : options.systemPrompt();
        log.info("[chat] 提问: {}, 参数: model={}, temperature={}, topP={}, maxTokens={}, n={}, stop={}, seed={}",
                userInput, model, options.temperature(), options.topP(), options.maxTokens(), options.n(),
                options.stop(), options.seed());

        ChatRequest request = new ChatRequest(
                model,
                List.of(ChatMessage.system(systemPrompt), ChatMessage.user(userInput)),
                options.temperature(),
                options.maxTokens(),
                options.topP(),
                options.n(),
                options.stop(),
                options.presencePenalty(),
                options.frequencyPenalty(),
                options.seed(),
                null);

        ChatResponse response = chatClient.complete(request);
        log.info("[chat] 回复: finishReason={}, usage={}, 内容={}",
                response.finishReason(), response.usage(), response.message().content());

        return new AskResult(
                null,
                response.message().content(),
                model,
                response.servedModel(),
                response.choiceCount(),
                response.usage(),
                response.finishReason(),
                response.reasoningContent(),
                response.trace());
    }

    /** AI 回复入库；失败只记日志，不影响返回。 */
    private void saveAssistantTurn(String sessionId, AskResult result) {
        try {
            ChatResponse.TokenUsage u = result.usage();
            store.appendAssistantMessage(sessionId, new ChatSessionRepository.AssistantTurn(
                    result.reply(),
                    result.reasoningContent(),
                    result.requestedModel(),
                    result.servedModel(),
                    u == null ? null : u.promptTokens(),
                    u == null ? null : u.completionTokens(),
                    u == null ? null : u.totalTokens(),
                    u == null ? null : u.reasoningTokens(),
                    result.finishReason(),
                    result.trace() == null ? null : (int) result.trace().elapsedMillis(),
                    toJsonSafe(result.trace())));
        } catch (Exception e) {
            log.error("[store] 保存 AI 回复失败 sessionId={}", sessionId, e);
        }
    }

    private String toJsonSafe(Object value) {
        try {
            return mapper.writeValueAsString(value);
        } catch (Exception e) {
            return null;
        }
    }

    private static boolean isBlank(String value) {
        return value == null || value.isBlank();
    }
}
