package com.study.agent.chat.application;

import com.study.agent.infra.LlmProperties;
import com.study.agent.chat.domain.port.AgentRepository;
import com.study.agent.chat.domain.port.ChatClient;
import com.study.agent.chat.domain.port.ChatSessionRepository;
import com.study.agent.chat.domain.model.ChatMessage;
import com.study.agent.chat.domain.model.LlmChannel;
import com.study.agent.chat.domain.model.SessionEntry;
import com.study.agent.chat.domain.model.SessionEvent;
import com.study.agent.chat.domain.model.SessionTree;
import com.study.agent.chat.domain.model.SessionUsage;
import com.study.agent.chat.domain.model.Turn;
import com.study.agent.chat.domain.model.TurnPolicy;
import com.study.agent.chat.domain.model.ChatRequest;
import com.study.agent.chat.domain.model.ChatResponse;
import com.study.agent.chat.domain.model.LlmCallTrace;
import com.study.agent.chat.domain.model.ToolCall;
import com.study.agent.chat.domain.model.ToolDefinition;
import com.study.agent.chat.domain.model.TimelineEntry;
import com.study.agent.chat.domain.model.ToolExecution;
import com.study.agent.chat.domain.port.Tool;
import com.study.agent.chat.domain.port.ToolRegistry;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.List;

/**
 * 多轮对话服务：载入历史（messages 累积机制）→ 组装 [system + 历史 + 本轮 user] → 调 ChatClient Port。
 *
 * 【本次目标】学习计划 2「多轮对话」：库里存的历史不再只是“展示用”，每轮调 LLM 前拼进 messages 数组，
 * 让模型记住前文（LLM 无状态，“记忆” = 每次把历史重新发给它）
 * 【完成标准】同一 sessionId 下先说“我叫 X”，再问“我叫什么”，模型能答对（看 trace.requestBody 里的 messages）
 * 【上下文管理】超长历史按条数截断（滑动窗口），token 级截断/摘要压缩是目标 4 的内容
 * 【里程碑】需求.md 目标 8 时本类演进为 agent loop。
 */
@Service
public class ChatAppService {

    private static final Logger log = LoggerFactory.getLogger(ChatAppService.class);

    // ---- 常量说明：人设的真值唯一来源是库里的 agent 表（数据与代码分离）----
    // 默认人设常量在 ChatSessionRepository（仅作启动 seed 与兜底）；改人设 = 改库，不再改代码。

    /**
     * 事件 type 常量（向后兼容引用）：类型化后真值在 SessionEvent.EventType.AGENT_SWITCH.code()。
     * 新增事件类型请加枚举值，不再加字符串常量。
     *
     * @deprecated 用 {@link SessionEvent.EventType#AGENT_SWITCH} 替代
     */
    @Deprecated(forRemoval = false)
    public static final String EVENT_TYPE_AGENT_SWITCH = SessionEvent.EventType.AGENT_SWITCH.code();

    /**
     * 一轮提问的执行策略（工具轮次 + 上下文窗口）：全应用同一份默认值。
     * 投影（SessionTree.projectToMessages）与工具循环（doAsk）都从这里取约束——
     * 未来按 agent/请求解析不同策略时只改这一个装配点。
     */
    private static final TurnPolicy DEFAULT_POLICY = TurnPolicy.defaults();

    private final ChatClient chatClient; // 只依赖 Port，不依赖实现
    private final LlmProperties properties;
    private final ChatSessionRepository store;
    private final AgentRepository agents;
    private final com.fasterxml.jackson.databind.ObjectMapper mapper;
    /** 工具注册表（工具管理）：每请求取启用工具集；来源（Bean/自定义 HTTP/未来 MCP）隔离在实现层。 */
    private final ToolRegistry toolRegistry;

    public ChatAppService(ChatClient chatClient, LlmProperties properties,
                       ChatSessionRepository store, AgentRepository agents,
                       com.fasterxml.jackson.databind.ObjectMapper mapper,
                       ToolRegistry toolRegistry) {
        this.chatClient = chatClient;
        this.properties = properties;
        this.store = store;
        this.agents = agents;
        this.mapper = mapper;
        this.toolRegistry = toolRegistry;
    }

    /**
     * 可调参数（null 表示用默认：模型/人设取配置，采样参数不传给上游）。
     * 与 {@link com.study.agent.interfaces.ChatController.AskRequest} 字段一一对应，含义见那里的逐字段注释。
     * 单独建模而不是直接塞 10 个方法参数，避免签名爆炸。
     */
    public record AskOptions(
            String model,
            String systemPrompt,
            /** 可选：会话绑定的 agent。新会话创建时绑定；续轮若与当前不同则触发切换（切换留痕，相同则幂等跳过）。 */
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
        /** 全部默认：等价于旧版 ask(message) 的行为。 */
        public static AskOptions defaults() {
            return new AskOptions(null, null, null, null, null, null, null, null, null, null, null);
        }
    }

    /** 一次提问的完整结果：文本 + 用量 + 终止原因 + 思考过程 + 模型 + 协议原文 + 会话生效人设与 agent。
     * lastEntryId：本轮树上最后一个事实的 entryId（无入库时为 null）——最终回复行的挂接点。 */
    public record AskResult(
            String sessionId,
            String reply,
            String requestedModel,
            String servedModel,
            Integer choiceCount,
            ChatResponse.TokenUsage usage,
            String finishReason,
            String reasoningContent,
            LlmCallTrace trace,
            String systemPrompt,
            String agentId,
            String agentName,
            /** 本轮工具执行明细（点单原文+结果原文；空 = 未用工具）。 */
            List<ToolExecution> toolExecutions,
            /** 本轮完整执行时间线（多跳 LLM 调用/工具执行/落库动作，按发生顺序；含存储标注）。 */
            List<TimelineEntry> timeline,
            String lastEntryId
    ) {
    }

    /** 切换 agent 的结果。event = 留痕文案（null 表示幂等跳过，未发生切换）。 */
    public record AgentSwitchResult(
            String sessionId,
            String agentId,
            String agentName,
            String systemPrompt,
            String event
    ) {
    }

    /** 旧签名保留：一次性调用，不入库（CLI 模式用）；人设取内置默认 agent。 */
    public AskResult ask(String userInput) {
        return doAsk(userInput, AskOptions.defaults(), List.of(), store.findDefaultSystemPrompt(), null, null);
    }

    /** 不入库的单次调用（保留旧签名，等价于无历史的多轮调用）；人设取内置默认 agent。 */
    public AskResult ask(String userInput, AskOptions options) {
        return doAsk(userInput, options, List.of(), store.findDefaultSystemPrompt(), null, null);
    }

    /**
     * 入库的会话式调用（Web 用）：sessionId 空 → 新建会话（标题=首句）。
     * 多轮流程：取历史（在落库本轮之前取，历史才是纯“之前轮次”）→ 落库本轮 → 带历史调 LLM → 回复入库。
     * 与 {@link #doAsk} 分开：CLI 一次性问答不应在数据库留会话。
     * 保存失败不挼住对话：回复照常返回，错误进日志（存储故障不该让消息丢在界面上）。
     */
    public AskResult askInSession(String userInput, AskOptions options, String sessionId, String userId) {
        String uid = normalizeUser(userId);
        boolean newSession = sessionId == null || sessionId.isBlank();
        if (!newSession) {
            // 多用户边界：旧会话先验归属。不存在与“不是你的”同报 404——不泄露存在性
            String owner = store.findOwner(sessionId);
            if (owner == null || !owner.equals(uid)) {
                throw new java.util.NoSuchElementException("会话不存在: " + sessionId);
            }
        }
        String sid = newSession
                ? store.createSession(userInput, options.agentId(), options.systemPrompt(), uid)
                : sessionId;
        // 续轮可切 agent（DSH agentPreset.select 语义）：请求带 agentId 且与当前不同 → 重组并留痕，相同则幂等跳过
        if (!newSession && !isBlank(options.agentId())) {
            switchAgent(sid, options.agentId(), uid);
        }
        log.info("[chat] 提问: {}, 参数: model={}, temperature={}, topP={}, maxTokens={}, n={}, stop={}, seed={}",
                userInput, options.model(), options.temperature(), options.topP(), options.maxTokens(), options.n(),
                options.stop(), options.seed());

        // 顺序关键：先投影再落库本轮消息。若反过来，本轮问题会同时出现在上下文尾部和 user 消息里，重复发给模型
        // 一次 turn 的编排：loadEntries→建 SessionTree→投影→append→持久化——
        // 领域聚合接管树坐标与截断投影，本类只做流程编排，不再手工算 parent/维护 leaf
        SessionTree tree = loadTree(sid);
        List<ChatMessage> history = tree.projectToMessages(DEFAULT_POLICY);
        log.info("[chat] 投影上下文 {} 条（树上 {} 条，窗口 {} 条）",
                history.size(), tree.entries().size(), DEFAULT_POLICY.maxMessages());
        // 生效人设每轮实时组装（会话覆盖 > agent 模板）：agent 改模板或会话换 agent，下一轮立即生效
        ChatSessionRepository.AgentBinding binding = store.findBinding(sid);
        String systemPrompt = binding == null ? null : binding.systemPrompt();
        if (systemPrompt == null || systemPrompt.isBlank()) {
            systemPrompt = ChatSessionRepository.DEFAULT_SYSTEM_PROMPT; // 会话行缺失时的最后防线
        }
        // 本轮 user 行挂当前 leaf 下（新会话 null = 树根）：树分配 entryId → 持久化照抄
        String userEntryId = null;
        try {
            SessionEntry.Draft userDraft = SessionEntry.Draft.simple(
                    SessionEntry.Type.USER, sid, userInput, toJsonSafe(options), tree.leaf());
            userEntryId = tree.append(tree.leaf(), userDraft);
            store.saveEntry(userDraft.withEntryId(userEntryId));
        } catch (Exception e) {
            log.error("[store] 保存用户消息失败 sessionId={}", sid, e);
        }
        // 中间态落库钩子：user 行入树成功才启用（挂接点缺失时硬入库会断链，宁可丢中间态不丢对话）
        ToolEntrySink sink = userEntryId == null ? null : new StoreToolEntrySink(sid, tree);
        AskResult result = doAsk(userInput, options, history, systemPrompt, sink, userEntryId);
        // 最终回复挂在本轮树上最后一个事实后面（无工具轮 = user 行；有工具轮 = 最后一条 tool 结果/存根行）
        saveAssistantTurn(sid, result, systemPrompt, result.lastEntryId());
        return new AskResult(
                sid,
                result.reply(),
                result.requestedModel(),
                result.servedModel(),
                result.choiceCount(),
                result.usage(),
                result.finishReason(),
                result.reasoningContent(),
                result.trace(),
                systemPrompt,
                binding == null ? null : binding.agentId(),
                binding == null ? null : binding.agentName(),
                result.toolExecutions(),
                result.timeline(),
                result.lastEntryId());
    }

    /**
     * 中途切换会话的 agent（DSH agentPreset.select 的应用层编排）：
     * 校验双方存在 → 改引用（历史不动，下一轮按新 agent 实时组装）→ 事件消息留痕。
     * 幂等：目标与当前相同则不动不留痕（event 返回 null）。
     * 会话不存在 / agent 不存在抛 {@link java.util.NoSuchElementException}，由接口层转 404。
     */
    public AgentSwitchResult switchAgent(String sessionId, String agentId, String userId) {
        String uid = normalizeUser(userId);
        String owner = store.findOwner(sessionId);
        if (owner == null || !owner.equals(uid)) {
            throw new java.util.NoSuchElementException("会话不存在: " + sessionId);
        }
        if (isBlank(agentId)) {
            throw new IllegalArgumentException("agentId 不能为空");
        }
        String targetId = agentId.strip();
        AgentRepository.AgentView target = agents.get(targetId);
        if (target == null) {
            throw new java.util.NoSuchElementException("agent 不存在: " + targetId);
        }
        ChatSessionRepository.AgentBinding current = store.findBinding(sessionId);
        if (current == null) {
            throw new java.util.NoSuchElementException("会话不存在: " + sessionId);
        }
        if (targetId.equals(current.agentId())) {
            return new AgentSwitchResult(sessionId, current.agentId(), current.agentName(),
                    current.systemPrompt(), null); // 幂等：已是该 agent
        }
        if (!store.switchAgent(sessionId, targetId)) {
            throw new java.util.NoSuchElementException("会话不存在: " + sessionId);
        }
        String event = "切换 Agent：" + current.agentName() + " → " + target.name();
        // 事件也上树（占位不进投影，投影按 EVENT 类型跳过）：树上事实完整，事件挂当前 leaf 下
        String leafBeforeSwitch;
        try {
            leafBeforeSwitch = store.loadLeafEntryId(sessionId);
        } catch (Exception e) {
            log.error("[store] 读 leaf 失败（事件照发，不挂树）sessionId={}", sessionId, e);
            leafBeforeSwitch = null;
        }
        // 类型化领域事件（SessionEvent）：EventType.code 落入 params_json.type，历史数据结构不变（零消费方兼容）；
        // Map.of 不接受 null → agentId 为空时用空串兜底（不能 String.valueOf，那会写入 "null" 字符串）
        SessionEvent event0 = SessionEvent.now(sessionId, SessionEvent.EventType.AGENT_SWITCH, event,
                java.util.Map.of(
                        "type", SessionEvent.EventType.AGENT_SWITCH.code(),
                        "fromAgentId", current.agentId() == null ? "" : current.agentId(),
                        "toAgentId", targetId),
                leafBeforeSwitch);
        try {
            store.saveEntry(SessionEntry.Draft.simple(SessionEntry.Type.EVENT, sessionId,
                    event0.content(), toJsonSafe(event0.payload()), event0.parentEntryId()));
        } catch (Exception e) {
            log.error("[store] 事件留痕入库失败（切换已生效，仅丢留痕）sessionId={}", sessionId, e);
        }
        log.info("[chat] 切换 agent sessionId={} {} -> {}", sessionId, current.agentId(), targetId);
        // 切换时清了会话级覆盖，新政效人设即新 agent 的模板
        return new AgentSwitchResult(sessionId, targetId, target.name(), target.systemPrompt(), event);
    }

    /** 会话列表（仅该用户的，多用户边界第二条：看不到别人的）。 */
    public List<ChatSessionRepository.SessionView> listSessions(String userId) {
        return store.listSessions(normalizeUser(userId));
    }

    /** 归档会话（仅归属者可操作，多用户边界第三条）。返回是否命中。 */
    public boolean archiveSession(String sessionId, String userId) {
        return store.archiveSession(sessionId, normalizeUser(userId));
    }

    /** 恢复归档会话（仅归属者可操作）。返回是否命中。 */
    public boolean restoreSession(String sessionId, String userId) {
        return store.restoreSession(sessionId, normalizeUser(userId));
    }

    /** 会话详情（仅归属者可见：不存在与不是你的同样返回 null → 404，不泄露存在性）。 */
    public ChatSessionRepository.SessionDetail getSession(String sessionId, String userId) {
        String uid = normalizeUser(userId);
        String owner = store.findOwner(sessionId);
        if (owner == null || !owner.equals(uid)) {
            return null;
        }
        return store.getSession(sessionId);
    }

    /**
     * 上下文投影出口（前端高亮"这一轮模型实际看到的上下文路径"用）：
     * 当前 leaf 回溯链经过 projectWithIds（跳过 EVENT/脏数据、滑窗截断）后真正进入模型上下文的 entryId 列表。
     * 只读不写、复用 loadTree 的退化策略；失败返回 null（前端拿不到投影就不显示高亮，不报错）。
     */
    public ContextProjection projectionOf(String sessionId, String userId) {
        String uid = normalizeUser(userId);
        String owner = store.findOwner(sessionId);
        if (owner == null || !owner.equals(uid)) {
            return null;
        }
        try {
            SessionTree tree = loadTree(sessionId);
            return new ContextProjection(tree.leaf(), tree.projectWithIds(DEFAULT_POLICY).stream()
                    .map(SessionTree.ProjectedMessage::entryId).toList());
        } catch (Exception e) {
            log.error("[chat] 读取会话投影失败 sessionId={}", sessionId, e);
            return null;
        }
    }

    /** 投影读模型：leafEntryId = 当前位置指针；entryIds = 实际发给模型的条目（时间正序，与 projectToMessages 同源）。 */
    public record ContextProjection(String leafEntryId, List<String> entryIds) {
    }

    /** 会话用量汇总（仅归属者可见）：单跳 TokenUsage 值对象累计成的账本读模型。会话不存在返回 null。 */
    public SessionUsage sessionUsage(String sessionId, String userId) {
        String uid = normalizeUser(userId);
        String owner = store.findOwner(sessionId);
        if (owner == null || !owner.equals(uid)) {
            return null;
        }
        return store.usageOf(sessionId);
    }

    /** userId 缺省归一：空白 → 本机默认用户（无登录时代的隐式身份显式化）。 */
    private static String normalizeUser(String userId) {
        return isBlank(userId) ? com.study.agent.chat.domain.model.User.LOCAL_ID : userId.strip();
    }

    /**
     * 纯调用：不碰存储（中间态入库通过 sink 注入，CLI 传 null 保持无库语义）。history 为该会话的历史消息（不含本轮，正序）；
     * systemPrompt 由调用方解析好（库里读），这里只负责拼装发送；parentEntryId 为本轮树上挂接点（user 行 entryId，无入库时 null）。
     * 返回的 AskResult.sessionId 恒为 null。
     */
    private AskResult doAsk(String userInput, AskOptions options, List<ChatMessage> history, String systemPrompt,
                            ToolEntrySink sink, String parentEntryId) {
        String model = isBlank(options.model()) ? properties.model() : options.model();
        log.info("[chat] 提问: {}, 参数: model={}, temperature={}, topP={}, maxTokens={}, n={}, stop={}, seed={}",
                userInput, model, options.temperature(), options.topP(), options.maxTokens(), options.n(),
                options.stop(), options.seed());

        // 树挂接点推进：本轮每个事实挂在 hookParent 下，初始值 = user 行（null = 树根）；
        // 中间态每次入库后推进到新 entryId，最终回复挂在本轮最后一个事实后面
        String hookParent = parentEntryId;

        // 多轮上下文组装（Turn 接管，4-1 前置结构重构）：system(每轮现拼) + 历史 + 本轮 user
        // 状态在 Turn 里 append-only 累积；system 不入库 → 中途换人设，下一轮立即生效
        Turn turn = Turn.begin(systemPrompt, history, userInput);

        // tools：功能说明书随请求发给模型；没有启用工具时不带该字段（模型自然不会点单）。
        // 每请求向注册表要（工具管理可随时启停/增删，下一次请求立即生效）
        List<Tool> enabledTools = toolRegistry.enabledTools();
        List<ToolDefinition> toolsForRequest = enabledTools.isEmpty() ? null
                : enabledTools.stream().map(Tool::definition).toList();

        // 领域不变量（LlmChannel 聚合）：模型 id 必须属于当前通道——配错在这里被人话报错拦截，
        // 而不是发到上游等一句迷惑性的 "The API key doesn't exist"
        properties.channel().validate(model);

        ChatRequest request = new ChatRequest(
                model,
                turn.snapshot(),
                options.temperature(),
                options.maxTokens(),
                options.topP(),
                options.n(),
                options.stop(),
                options.presencePenalty(),
                options.frequencyPenalty(),
                options.seed(),
                null,
                toolsForRequest);

        // ---- 执行时间线（可观测性）：每跳 LLM 调用/每次工具执行按发生顺序追加，标注存储位置 ----
        // 排查问题的第一问永远是"这个现象去哪查"——时间线直接给出答案
        List<TimelineEntry> timeline = new ArrayList<>();
        timeline.add(TimelineEntry.now("user_in", "用户提问入库", TimelineEntry.DB,
                "chat_message 表（user 行，提问原文 + 参数快照 params_json）",
                null));

        turn.markCalling();
        ChatResponse response = chatClient.complete(request);
        // 时间线树化：顶层 user_in ← 各跳 llm_call；工具块挂当前跳（前端按 parentId 缩进）
        timeline.add(TimelineEntry.nowAt("llm_call_1", "user_in", "llm_call", "模型调用 #1", TimelineEntry.MEMORY,
                "随响应返回前端 + 应用日志（不落库；最后一跳另存 trace_json）",
                null));
        timeline.set(timeline.size() - 1, withTraceDetail(timeline.get(timeline.size() - 1), response.trace()));
        log.info("[chat] 回复: finishReason={}, usage={}, 内容={}",
                response.finishReason(), response.usage(), response.message().content());

        // ---- 工具轮（学习计划 3-2：多轮点单循环）----
        // 核心认知：模型不执行代码，只是"点单"（finish_reason=tool_calls + 结构化参数）；
        // 执行权在我们：执行 → role=tool 回填 → 再调一次让模型把结果说成人话。
        // 3-2 升级：3-1 只跑一拍，串联任务（如 geocode→weather_forecast）会在第二跳被拦截；
        // 现在 while 包住四拍，模型连点几张、连轮点单都执行，直到不再点单或达到轮次上限。
        List<ToolExecution> toolExecutions = new ArrayList<>();
        // Turn 状态机：RECEIVED → CALLING ↔ TOOL_EXECUTING → ANSWERED；跳与跳之间靠 snapshot 整体重发
        // 轮次预算（TurnPolicy 值对象）：防模型无限点单；投影窗口同源（DEFAULT_POLICY）——
        // 未来深度调研等模式可解析出不同 policy，不改流程代码
        final TurnPolicy policy = DEFAULT_POLICY;
        int round = 0;
        while (response.message().toolCalls() != null && !response.message().toolCalls().isEmpty()) {
            if (++round > policy.maxRounds()) {
                log.warn("[chat] 工具轮次已达上限 {}，剩余点单不再执行: {}",
                        policy.maxRounds(),
                        response.message().toolCalls().stream().map(ToolCall::name).toList());
                break;
            }
            log.info("[chat] 工具轮 round={}: 模型点单 {}", round,
                    response.message().toolCalls().stream().map(ToolCall::name).toList());
            turn.markToolExecuting();
            // 点单存根原样回传（协议要求：tool 结果靠 tool_call_id 挂在它下面）
            turn.appendStub(response.message().toolCalls());
            // 中间态入库：存根行（模型点单是既成事实，刷新回放/存根回传协议从此由库数据保证）
            String stubEntryId = null;
            if (sink != null) {
                stubEntryId = sink.onStub(response.message().toolCalls(), hookParent);
                if (stubEntryId != null) hookParent = stubEntryId;
            }
            for (ToolCall call : response.message().toolCalls()) {
                Tool tool = enabledTools.stream()
                        .filter(t -> t.definition().name().equals(call.name()))
                        .findFirst().orElse(null);
                String result;
                if (tool == null) {
                    result = "未知工具: " + call.name() + "（可用: "
                            + (toolsForRequest == null ? "无" : toolsForRequest.stream()
                            .map(ToolDefinition::name).toList()) + "）";
                } else {
                    try {
                        result = tool.execute(call.argumentsJson());
                    } catch (Exception e) {
                        result = "工具执行失败: " + e.getMessage(); // 失败也回填（不中断），模型可见原因
                    }
                }
                turn.appendResult(call.id(), result);
                // 中间态入库：结果行（结果也是既成事实；存根持久化失败时退而挂当前 hookParent，不丢内容）
                if (sink != null) {
                    String resultEntryId = sink.onToolResult(call.id(), result,
                            stubEntryId != null ? stubEntryId : hookParent);
                    if (resultEntryId != null) hookParent = resultEntryId;
                }
                toolExecutions.add(new ToolExecution(call.name(), call.argumentsJson(), result));
                log.info("[chat] 工具回填: {}({}) -> {}", call.name(), call.id(), abbreviate(result, 200));
            }

            // 工具执行条目（挂当前跳 llm_call）：点单原文+结果原文合并成一份详情；中间态已独立入库（存根行+结果行）
            String toolDetail;
            try {
                toolDetail = toJsonSafe(response.message().toolCalls());
            } catch (Exception ex) {
                toolDetail = null;
            }
            String execDetail = toolDetail == null ? null : toolDetail + "\n---- 执行结果 ----\n"
                    + toolExecutions.subList(toolExecutions.size() - response.message().toolCalls().size(), toolExecutions.size())
                    .stream().map(e -> e.toolName() + " -> " + e.result()).collect(java.util.stream.Collectors.joining("\n"));
            timeline.add(TimelineEntry.nowAt("tool_exec_" + round, "llm_call_" + round, "tool_exec",
                    "工具执行 " + response.message().toolCalls().stream().map(ToolCall::name).toList(),
                    TimelineEntry.DB,
                    "chat_message 表（存根行 role=assistant(params_json.toolCalls) + 结果行 role=tool(params_json.toolCallId)）",
                    execDetail));

            turn.markCalling();
            ChatRequest nextRequest = new ChatRequest(
                    model,
                    turn.snapshot(),
                    options.temperature(),
                    options.maxTokens(),
                    options.topP(),
                    options.n(),
                    options.stop(),
                    options.presencePenalty(),
                    options.frequencyPenalty(),
                    options.seed(),
                    null,
                    toolsForRequest);
            response = chatClient.complete(nextRequest);
            timeline.add(TimelineEntry.nowAt("llm_call_" + (round + 1), "user_in", "llm_call", "模型调用 #" + (round + 1), TimelineEntry.MEMORY,
                    "随响应返回前端 + 应用日志（不落库；最后一跳另存 trace_json）",
                    toJsonSafe(response.trace())));
            log.info("[chat] 回填后第 {} 跳: finishReason={}, usage={}, 内容={}",
                    round + 1, response.finishReason(), response.usage(), response.message().content());
        }

        // 循环退出（无点单或达到轮次上限）：本轮工作结束
        turn.markAnswered();
        log.info("[chat] Turn 结束: status={}, log 长度={}", turn.status(), turn.size());

        return new AskResult(
                null,
                response.message().content(),
                model,
                response.servedModel(),
                response.choiceCount(),
                response.usage(),
                response.finishReason(),
                response.reasoningContent(),
                response.trace(),
                null,
                null,
                null,
                toolExecutions,
                List.copyOf(timeline),
                hookParent);
    }

    /** 时间线条目补详情（trace JSON 原文）；record 不可变，用重建追加（id/parentId 因果结构保留）。 */
    private TimelineEntry withTraceDetail(TimelineEntry e, LlmCallTrace trace) {
        return new TimelineEntry(e.id(), e.parentId(), e.at(), e.phase(), e.title(), e.storage(), e.storageNote(), toJsonSafe(trace));
    }

    /** 日志用：长文本截断，避免刷屏。 */
    private static String abbreviate(String s, int max) {
        if (s == null) return "null";
        return s.length() <= max ? s : s.substring(0, max) + "...(截断)";
    }

    /**
     * 加载会话树（读侧入口）：loadEntries + loadLeafEntryId → SessionTree.of。
     * 加载失败退化为空树（投影得空上下文）：少带历史不该让本轮问答直接失败。
     */
    private SessionTree loadTree(String sessionId) {
        try {
            return SessionTree.of(sessionId, store.loadEntries(sessionId), store.loadLeafEntryId(sessionId));
        } catch (Exception e) {
            log.error("[store] 加载会话树失败，本轮退化为单轮对话 sessionId={}", sessionId, e);
            return SessionTree.of(sessionId, List.of(), null);
        }
    }

    /** AI 回复入库（挂在 parentEntryId 下）；失败只记日志，不影响返回。params_json 对象化：{toolExecutions, timeline}（旧数据是纯数组，读侧兼容）。 */
    private void saveAssistantTurn(String sessionId, AskResult result, String systemPromptSnapshot, String parentEntryId) {
        try {
            ChatResponse.TokenUsage u = result.usage();
            // 时间线补上“回复落库”这条（它在落库动作发生时才能记）：顶层条目，与 user_in 同级
            java.util.List<TimelineEntry> timeline = new ArrayList<>(result.timeline() == null ? List.of() : result.timeline());
            timeline.add(TimelineEntry.now("assistant_saved", "AI 回复入库", TimelineEntry.DB,
                    "chat_message 表（assistant 行：正文/用量 + params_json 存工具明细与时间线）",
                    null));
            store.saveEntry(SessionEntry.Draft.fromAssistant(sessionId, new ChatSessionRepository.AssistantTurn(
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
                    toJsonSafe(result.trace()),
                    toJsonSafe(java.util.Map.of("toolExecutions",
                            result.toolExecutions() == null ? List.of() : result.toolExecutions(),
                            "timeline", timeline,
                            // 轻量审计：回复落库时快照当时生效的人设（system 不入库、每轮现拼，
                            // 不快照则"这条回复当时用的哪版人设"永远无法回答）；
                            // 参数来自 askInSession（doAsk 返回的 result.systemPrompt 恒 null，不能用）
                            "systemPrompt", systemPromptSnapshot == null ? "" : systemPromptSnapshot))),
                parentEntryId));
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

    /**
     * 工具轮中间态入库钩子：每跳的存根行与每条结果行入库时调用（返回 entryId 供后续挂接）。
     * CLI 一次性问答传 null——doAsk 保持纯调用语义（不碰存储），入库动作由会话路径显式注入。
     */
    interface ToolEntrySink {
        /** assistant(toolCalls) 存根行入库（一张单可能含多个调用，一行带全部）。返回新 entryId。 */
        String onStub(List<ToolCall> calls, String parentEntryId);

        /** role=tool 结果行入库。返回新 entryId。 */
        String onToolResult(String callId, String result, String parentEntryId);
    }

    private static boolean isBlank(String value) {
        return value == null || value.isBlank();
    }

    /** 钩子的存储实现：树 + 仓储双写——内存树即时挂接（下一次 append 的 parent），仓储照抄落库。
     *  存根行 params_json={toolCalls:[…]}，结果行 params_json={toolCallId}——投影重建协议的数据基础。 */
    private final class StoreToolEntrySink implements ToolEntrySink {
        private final String sessionId;
        private final SessionTree tree;

        StoreToolEntrySink(String sessionId, SessionTree tree) {
            this.sessionId = sessionId;
            this.tree = tree;
        }

        @Override
        public String onStub(List<ToolCall> calls, String parentEntryId) {
            try {
                SessionEntry.Draft draft = SessionEntry.Draft.simple(
                        SessionEntry.Type.TOOL_CALL, sessionId,
                        "", // content 协议上为空（模型不说话只点单）
                        toJsonSafe(java.util.Map.of("toolCalls", calls)), parentEntryId);
                String entryId = tree.append(parentEntryId, draft);
                return store.saveEntry(draft.withEntryId(entryId));
            } catch (Exception e) {
                log.error("[store] 工具存根行入库失败（对话不受影响）sessionId={}", sessionId, e);
                return null;
            }
        }

        @Override
        public String onToolResult(String callId, String result, String parentEntryId) {
            try {
                SessionEntry.Draft draft = SessionEntry.Draft.simple(
                        SessionEntry.Type.TOOL_RESULT, sessionId, result,
                        toJsonSafe(java.util.Map.of("toolCallId", callId)), parentEntryId);
                String entryId = tree.append(parentEntryId, draft);
                return store.saveEntry(draft.withEntryId(entryId));
            } catch (Exception e) {
                log.error("[store] 工具结果行入库失败（对话不受影响）sessionId={}", sessionId, e);
                return null;
            }
        }
    }
}
