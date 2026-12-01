package com.cardinal.agent.chat.application;

import com.cardinal.agent.infra.LlmProperties;
import com.cardinal.agent.chat.domain.model.entity.Agent;
import com.cardinal.agent.chat.domain.model.valueobj.ChatMessage;
import com.cardinal.agent.chat.domain.model.entity.LlmChannel;
import com.cardinal.agent.chat.domain.model.valueobj.LlmCallTrace;
import com.cardinal.agent.chat.domain.model.valueobj.LlmReply;
import com.cardinal.agent.chat.domain.model.valueobj.LlmRequest;
import com.cardinal.agent.chat.domain.model.valueobj.LlmResponse;
import com.cardinal.agent.chat.domain.model.valueobj.LoopPolicy;
import com.cardinal.agent.chat.domain.model.entity.Session;
import com.cardinal.agent.chat.domain.model.entity.SessionNode;
import com.cardinal.agent.chat.domain.model.valueobj.SessionUsage;
import com.cardinal.agent.chat.domain.model.valueobj.ToolCall;
import com.cardinal.agent.chat.domain.model.entity.ToolDefinition;
import com.cardinal.agent.chat.domain.model.valueobj.ToolExecution;
import com.cardinal.agent.chat.domain.model.valueobj.TimelineEntry;
import com.cardinal.agent.chat.domain.model.valueobj.Usage;
import com.cardinal.agent.chat.adapter.llm.ChatClientFactory;
import com.cardinal.agent.chat.domain.port.AgentRepository;
import com.cardinal.agent.chat.domain.port.ChatSessionRepository;
import com.cardinal.agent.chat.domain.port.LlmChannelRepository;
import com.cardinal.agent.chat.domain.port.Tool;
import com.cardinal.agent.chat.domain.port.ToolRegistry;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * 对话应用服务：一次用户提问的完整编排。
 *
 * 【流程】（一屏看完，每步一个动作）
 *   1. 归属校验 / 新建会话（agent 创建时定型）
 *   2. 加载会话聚合 → 投影历史 → 用户输入入树
 *   3. 循环：模型调用 → 说话则入树收工；点单则执行工具、结果回树、再调（预算内）
 *   4. 返回：回复 + 计费 + 工具明细 + 时间线
 *
 * 【新模型的红利】树上每 append 一个节点就落库一次，投影（Session.projectToMessages）
 * 永远从 leaf 回溯——下一跳发什么、刷新页面回放什么、计费账目在哪，全是同一份树上事实，
 * 不再有"内存工作态 + 存储双写"两套状态。
 *
 * 【多渠道】LLM 渠道（端点+协议+key+模型清单）存库可管理：请求按 channelId 选渠道，
 * 缺省用默认渠道；client 由工厂按渠道提供（协议适配器按渠道缓存）。
 */
@Service
public class ChatAppService {

    private static final Logger log = LoggerFactory.getLogger(ChatAppService.class);

    /** 一次提问的执行策略：全应用同一份默认值（工具循环预算 + 上下文窗口）。 */
    private static final LoopPolicy POLICY = LoopPolicy.defaults();

    private final LlmChannelRepository channels;
    private final ChatClientFactory clientFactory;
    private final ChatSessionRepository store;
    private final AgentRepository agents;
    private final ObjectMapper mapper;
    /** 工具注册表：每请求取启用工具集（来源差异隔离在实现层）。 */
    private final ToolRegistry toolRegistry;

    public ChatAppService(ChatClientFactory clientFactory, LlmChannelRepository channels,
                          ChatSessionRepository store, AgentRepository agents,
                          ObjectMapper mapper, ToolRegistry toolRegistry) {
        this.clientFactory = clientFactory;
        this.channels = channels;
        this.store = store;
        this.agents = agents;
        this.mapper = mapper;
        this.toolRegistry = toolRegistry;
    }

    /**
     * 可调参数（null = 用默认：渠道/人设取默认值，采样参数不传给上游）。
     * channelId：本次提问用哪个 LLM 渠道（null = 默认渠道）；模型默认取渠道清单第一个。
     * agentId 仅在新会话创建时生效（绑定定型）；会话不支持中途换 agent，要换人设开新会话。
     */
    public record AskOptions(
            String model,
            String channelId,
            String agentId,
            Double temperature,
            Double topP,
            Integer maxTokens,
            Integer n,
            List<String> stop,
            Double presencePenalty,
            Double frequencyPenalty,
            Long seed
    ) {
        public static AskOptions defaults() {
            return new AskOptions(null, null, null, null, null, null, null, null, null, null, null);
        }
    }

    /** 一次提问的完整结果：回复 + 计费 + 协议原文 + 生效人设 + 工具明细 + 时间线 + 本轮最后节点。 */
    public record AskResult(
            String sessionId,
            String reply,
            String requestedModel,
            String servedModel,
            Integer choiceCount,
            Usage usage,
            String finishReason,
            String reasoningContent,
            LlmCallTrace trace,
            String systemPrompt,
            String agentId,
            String agentName,
            /** 本次实际使用的渠道名（多渠道展示用）。 */
            String channelName,
            /** 本轮工具执行明细（点单原文+结果原文；空 = 未用工具）。 */
            List<ToolExecution> toolExecutions,
            /** 本轮执行时间线（按发生顺序）。 */
            List<TimelineEntry> timeline,
            /** 本轮树上最后一个节点的 id（最终回复的挂接点）。 */
            String lastNodeId
    ) {
    }

    /** 一次性调用（CLI 用）：不入库，人设取内置默认 agent。 */
    public AskResult ask(String userInput) {
        return runConversation(userInput, AskOptions.defaults(), memorySession(), store.findDefaultSystemPrompt(), null, null);
    }

    /** 一次性调用（CLI 用，带参数）：不入库。 */
    public AskResult ask(String userInput, AskOptions options) {
        return runConversation(userInput, options, memorySession(), store.findDefaultSystemPrompt(), null, null);
    }

    /**
     * 会话式调用（Web 用）：sessionId 空 → 新建会话（agentId 定型绑定）。
     * 保存失败不拦住对话：回复照常返回，错误进日志——存储故障不该让消息丢在界面上。
     */
    public AskResult askInSession(String userInput, AskOptions options, String sessionId, String userId) {
        return askInSession(userInput, options, sessionId, userId, null);
    }

    /**
     * 会话式调用 + 事件订阅（SSE 用）：sink 非空时循环边跑边发事件；
     * 同步调用方传 null，行为与事件化前完全一致。
     */
    public AskResult askInSession(String userInput, AskOptions options, String sessionId, String userId,
                                  java.util.function.Consumer<ChatEvent> sink) {
        String uid = normalizeUser(userId);
        boolean newSession = sessionId == null || sessionId.isBlank();
        if (!newSession) {
            // 多用户边界：旧会话先验归属。不存在与"不是你的"同报 404——不泄露存在性
            String owner = store.findOwner(sessionId);
            if (owner == null || !owner.equals(uid)) {
                throw new java.util.NoSuchElementException("会话不存在: " + sessionId);
            }
        }
        String sid = newSession ? store.createSession(userInput, options.agentId(), uid) : sessionId;
        ChatSessionRepository.AgentBinding binding = store.findBinding(sid);
        String systemPrompt = binding == null || isBlank(binding.systemPrompt())
                ? ChatSessionRepository.DEFAULT_SYSTEM_PROMPT
                : binding.systemPrompt();
        Session session = loadSession(sid);
        log.info("[chat] 提问: {}, 会话={}, 树上已有 {} 个节点", abbreviate(userInput, 80), sid, session.nodes().size());
        return runConversation(userInput, options, session, systemPrompt, sid, sink);
    }

    /**
     * 一次提问的完整编排（会话式与 CLI 共用同一实现；sessionId 为 null = 纯内存不落库）。
     *
     * 【事件化】循环只广播事件（ChatEvent），timeline 是 TimelineCollector 订阅事件的产物；
     * sink 非空时事件同时推给外部订阅者（SSE）。树持久化保持循环内逐节点落库（树是真源，不变）。
     *
     * 循环出口（三选一，必有其一）：
     *   a. 模型说话（TextAnswer）→ 入树，本轮结束；
     *   b. 达到工具循环预算 → 点单入树、预算内不执行，回填上限提示，本轮结束；
     *   c. 模型点单且预算内 → 执行工具、结果回树，进入下一跳。
     */
    private AskResult runConversation(String userInput, AskOptions options, Session session,
                                      String systemPrompt, String sessionId, java.util.function.Consumer<ChatEvent> sink) {
        // 事件订阅链：timeline 收集器永远在（同步结果靠它）；外部 sink 可选
        List<java.util.function.Consumer<ChatEvent>> sinks = new ArrayList<>();
        TimelineCollector collector = new TimelineCollector();
        sinks.add(collector);
        if (sink != null) {
            sinks.add(sink);
        }

        // ⓪ 渠道解析：channelId 空用默认；不存在则 404
        LlmChannel channel = resolveChannel(options.channelId());
        String model = isBlank(options.model()) ? channel.defaultModel() : options.model();
        // 领域不变量（LlmChannel）：模型 id 必须属于当前渠道——配错在这里被人话报错拦截
        channel.validate(model);
        var chatClient = clientFactory.forChannel(channel);

        // ① 用户输入入树（挂当前 leaf 下；新会话 null = 树根）
        SessionNode.UserInput userNode = session.appendUserInput(session.leaf(), userInput);
        persist(sessionId, userNode, null);
        emit(sinks, new ChatEvent.AskStarted(sessionId, userInput, model, channel.name()));

        // ② 工具说明书：注册表取启用集 → agent 白名单过滤（agent 缺失/无白名单 = 全部放行）
        List<Tool> enabledTools = filterByAgent(toolRegistry.enabledTools(), session.agentId());
        List<ToolDefinition> toolsForRequest = enabledTools.isEmpty() ? null
                : enabledTools.stream().map(Tool::definition).toList();

        // ③ 模型调用循环（budget+1 = 预算内最后一跳也允许模型点单，但点单不再执行）
        String parentId = userNode.nodeId();
        List<ToolExecution> toolExecutions = new ArrayList<>();
        LlmReply reply = null;
        Usage usage = null;
        int hops = 0;
        while (true) {
            hops++;
            final int hopNow = hops;
            reply = chatClient.completeStream(
                    buildRequest(model, systemPrompt, session, options, toolsForRequest),
                    delta -> emit(sinks, new ChatEvent.MessageDelta(hopNow, delta.kind(), delta.text())));
            usage = Usage.of(model, reply);
            emit(sinks, new ChatEvent.MessageCompleted(hops,
                    reply.response() instanceof LlmResponse.ToolCallRequest ? "tool_calls" : "text",
                    reply.finishReason(), toJsonSafe(reply.trace())));
            log.info("[chat] 第 {} 跳: finishReason={}, usage={}", hops, reply.finishReason(), usage);

            // 出口 a：模型说话 → 入树，结束
            if (!(reply.response() instanceof LlmResponse.ToolCallRequest callRequest)) {
                SessionNode.LlmCall finalNode = session.appendLlmCall(parentId, reply.response(), usage,
                        toJsonSafe(reply.trace()));
                persist(sessionId, finalNode, displayJsonFor(toolExecutions, collector.timeline(), systemPrompt));
                parentId = finalNode.nodeId();
                break;
            }

            // 点单入树（模型点单是既成事实，即使达到预算也要留痕）
            SessionNode.LlmCall stubNode = session.appendLlmCall(parentId, callRequest, usage,
                    toJsonSafe(reply.trace()));
            persist(sessionId, stubNode, null);
            parentId = stubNode.nodeId();

            // 出口 b：达到工具循环预算 → 不执行，回填上限提示（协议上点单必须有结果，回填保配对完整）
            if (hops > POLICY.maxToolRounds()) {
                log.warn("[chat] 工具循环已达上限 {}，剩余点单不再执行", POLICY.maxToolRounds());
                emit(sinks, new ChatEvent.BudgetExceeded(hops, POLICY.maxToolRounds()));
                for (ToolCall call : callRequest.calls()) {
                    SessionNode.ToolResult r = session.appendToolResult(parentId, call.id(), call.name(),
                            call.argumentsJson(), "（已达工具循环上限 " + POLICY.maxToolRounds() + "，本轮不再执行工具）", true);
                    persist(sessionId, r, null);
                    parentId = r.nodeId();
                }
                break;
            }

            // 出口 c：逐单执行工具（失败也回填——失败原因就是结果，模型看得见才能自纠）
            for (ToolCall call : callRequest.calls()) {
                emit(sinks, new ChatEvent.ToolCallStarted(hops, call.id(), call.name(), call.argumentsJson()));
                Tool tool = enabledTools.stream()
                        .filter(t -> t.definition().name().equals(call.name()))
                        .findFirst().orElse(null);
                String result;
                boolean failed;
                if (tool == null) {
                    result = "未知工具: " + call.name() + "（可用: "
                            + (toolsForRequest == null ? "无" : toolsForRequest.stream()
                                    .map(ToolDefinition::name).toList()) + "）";
                    failed = true;
                } else {
                    try {
                        result = tool.execute(call.argumentsJson());
                        failed = false;
                    } catch (Exception e) {
                        result = "工具执行失败: " + e.getMessage();
                        failed = true;
                    }
                }
                SessionNode.ToolResult resultNode = session.appendToolResult(parentId, call.id(),
                        call.name(), call.argumentsJson(), result, failed);
                persist(sessionId, resultNode, null);
                parentId = resultNode.nodeId();
                toolExecutions.add(new ToolExecution(call.name(), call.argumentsJson(), result));
                log.info("[chat] 工具回填: {}({}) -> {}", call.name(), call.id(), abbreviate(result, 200));
                // detail = 本工具的点单+结果（JSON 结构化，前端弹窗直接美化展示；老数据为 null 显示「无数据」）
                emit(sinks, new ChatEvent.ToolCallCompleted(hops, call.name(), failed,
                        abbreviate(result, 200),
                        toJsonSafe(new ToolExecution(call.name(), call.argumentsJson(), result))));
            }
        }

        // ④ 汇总返回（usage/finishReason/思考过程都来自最后一跳）：timeline = collector 的订阅产物
        ChatSessionRepository.AgentBinding binding = sessionId == null ? null : store.findBinding(sessionId);
        emit(sinks, new ChatEvent.AssistantSaved(parentId));
        List<TimelineEntry> timeline = collector.timeline();
        ChatAppService.AskResult result = new AskResult(
                sessionId,
                reply.content(),
                model,
                usage == null ? null : usage.servedModel(),
                reply.choiceCount(),
                usage,
                reply.finishReason(),
                reply.reasoningContent(),
                reply.trace(),
                systemPrompt,
                binding == null ? null : binding.agentId(),
                binding == null ? null : binding.agentName(),
                channel.name(),
                toolExecutions,
                List.copyOf(timeline),
                parentId);
        emit(sinks, new ChatEvent.AgentCompleted(result));
        return result;
    }

    /** 事件发射：订阅者异常不炸循环（观察者故障不该影响做事）。 */
    private void emit(List<java.util.function.Consumer<ChatEvent>> sinks, ChatEvent event) {
        for (java.util.function.Consumer<ChatEvent> s : sinks) {
            try {
                s.accept(event);
            } catch (Exception e) {
                log.warn("[chat] 事件订阅者异常: {}", e.getMessage());
            }
        }
    }

    /** 渠道解析：id 空 → 默认渠道；不存在 → 404。 */
    private LlmChannel resolveChannel(String channelId) {
        LlmChannel channel = (channelId == null || channelId.isBlank())
                ? channels.loadDefaultAggregate()
                : channels.loadAggregate(channelId);
        if (channel == null) {
            throw new java.util.NoSuchElementException("渠道不存在: " + channelId);
        }
        return channel;
    }

    // ---- 组装辅助 ----

    /** 组装模型请求：system（现拼，不入树）+ 会话投影（含本轮所有已发生事实）。 */
    private LlmRequest buildRequest(String model, String systemPrompt, Session session,
                                    AskOptions options, List<ToolDefinition> tools) {
        List<ChatMessage> messages = new ArrayList<>();
        messages.add(ChatMessage.system(systemPrompt));
        messages.addAll(session.projectToMessages(POLICY));
        return new LlmRequest(model, messages, options.temperature(), options.maxTokens(), options.topP(),
                options.n(), options.stop(), options.presencePenalty(), options.frequencyPenalty(),
                options.seed(), null, tools);
    }

    /** agent 白名单过滤：agent 不存在或无白名单 = 全部放行。 */
    private List<Tool> filterByAgent(List<Tool> tools, String agentId) {
        if (agentId == null) {
            return tools;
        }
        AgentRepository.AgentView view = agents.get(agentId);
        if (view == null || view.toolIds().isEmpty()) {
            return tools;
        }
        Agent agent = new Agent(view.id(), view.name(), view.systemPrompt(), view.toolIds(), view.builtin());
        return tools.stream().filter(t -> agent.allowsTool(t.definition().name())).toList();
    }

    /** 正文节点的展示附件：工具明细 + 时间线 + 人设快照（前端读 params_json 展示，不属于领域事实）。 */
    private String displayJsonFor(List<ToolExecution> toolExecutions, List<TimelineEntry> timeline,
                                  String systemPromptSnapshot) {
        return toJsonSafe(Map.of(
                "toolExecutions", toolExecutions,
                "timeline", timeline,
                "systemPrompt", systemPromptSnapshot == null ? "" : systemPromptSnapshot));
    }

    /** 落库（append-only 唯一写点）：sessionId 为 null = CLI 纯内存，不碰存储。失败只记日志不拦对话。 */
    private void persist(String sessionId, SessionNode node, String displayJson) {
        if (sessionId == null) {
            return;
        }
        try {
            store.saveNode(sessionId, node, displayJson);
        } catch (Exception e) {
            log.error("[store] 节点入库失败 sessionId={} nodeId={}", sessionId, node.nodeId(), e);
        }
    }

    /** 加载会话聚合（读侧入口）：加载失败退化为空树（少带历史，不让本轮问答直接失败）。 */
    private Session loadSession(String sessionId) {
        try {
            ChatSessionRepository.AgentBinding binding = store.findBinding(sessionId);
            return Session.of(sessionId, binding == null ? null : binding.agentId(),
                    store.loadNodes(sessionId), store.loadLeafNodeId(sessionId));
        } catch (Exception e) {
            log.error("[store] 加载会话失败，本轮退化为单轮对话 sessionId={}", sessionId, e);
            return Session.of(sessionId, null, List.of(), null);
        }
    }

    /** CLI 一次性问答用的空会话（不落库，树只活在本次调用内存里）。 */
    private Session memorySession() {
        return Session.of(null, null, List.of(), null);
    }

    /** userId 缺省归一：空白 → 本机默认用户。 */
    private static String normalizeUser(String userId) {
        return isBlank(userId) ? com.cardinal.agent.chat.domain.model.valueobj.User.LOCAL_ID : userId.strip();
    }

    // ---- 会话管理（转 port，仅归属校验在此）----

    /** 会话列表（仅该用户的）。 */
    public List<ChatSessionRepository.SessionView> listSessions(String userId) {
        return store.listSessions(normalizeUser(userId));
    }

    /** 归档会话（仅归属者）。 */
    public boolean archiveSession(String sessionId, String userId) {
        return store.archiveSession(sessionId, normalizeUser(userId));
    }

    /** 恢复归档会话（仅归属者）。 */
    public boolean restoreSession(String sessionId, String userId) {
        return store.restoreSession(sessionId, normalizeUser(userId));
    }

    /** 会话详情（仅归属者可见：不存在与不是你的同样返回 null → 404）。 */
    public ChatSessionRepository.SessionDetail getSession(String sessionId, String userId) {
        String uid = normalizeUser(userId);
        String owner = store.findOwner(sessionId);
        if (owner == null || !owner.equals(uid)) {
            return null;
        }
        return store.getSession(sessionId);
    }

    /** 上下文投影出口（前端高亮"模型实际看到的上下文"用）。失败返回 null（前端不显示高亮）。 */
    public ContextProjection projectionOf(String sessionId, String userId) {
        String uid = normalizeUser(userId);
        String owner = store.findOwner(sessionId);
        if (owner == null || !owner.equals(uid)) {
            return null;
        }
        try {
            Session session = loadSession(sessionId);
            List<String> ids = session.projectWithIds(POLICY).stream().map(Session.Projected::nodeId).toList();
            return new ContextProjection(session.leaf(), ids);
        } catch (Exception e) {
            log.error("[chat] 读取会话投影失败 sessionId={}", sessionId, e);
            return null;
        }
    }

    /** 投影读模型：leafNodeId = 当前位置；nodeIds = 实际发给模型的节点（时间正序）。 */
    public record ContextProjection(String leafNodeId, List<String> nodeIds) {
    }

    /** 会话用量汇总（仅归属者可见）。会话不存在返回 null。 */
    public SessionUsage sessionUsage(String sessionId, String userId) {
        String uid = normalizeUser(userId);
        String owner = store.findOwner(sessionId);
        if (owner == null || !owner.equals(uid)) {
            return null;
        }
        return store.usageOf(sessionId);
    }

    // ---- 小工具 ----

    private String toJsonSafe(Object value) {
        try {
            return mapper.writeValueAsString(value);
        } catch (Exception e) {
            return null;
        }
    }

    private static String abbreviate(String s, int max) {
        if (s == null) return "null";
        return s.length() <= max ? s : s.substring(0, max) + "...(截断)";
    }

    private static boolean isBlank(String value) {
        return value == null || value.isBlank();
    }
}
