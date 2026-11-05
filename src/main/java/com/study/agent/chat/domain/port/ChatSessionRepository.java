package com.study.agent.chat.domain.port;

import java.util.List;

/**
 * Port：会话与消息的持久化仓储（仓储模式：接口在领域层，实现在外层适配器）。
 *
 * 换存储技术（PostgreSQL → H2 → 内存）只换 adapter/persistence 下的实现类，
 * 应用层与接口层零改动——这是依赖倒置在这个项目里最直接的收益。
 *
 * 数据形状（嵌套 record）刻意定义在接口里：仓储的入参/出参属于"契约的一部分"，
 * 与实现共用同一套类型，避免实现层与领域层各造一套再互相转换。
 */
public interface ChatSessionRepository {

    /**
     * 内置默认 agent 的人设内容：仅在启动 seed（写入 agent 表 default 行）时使用。
     * 真值的唯一来源是库里的 agent 表（数据与代码分离）；代码里不再有任何拼接用的常量。
     */
    String DEFAULT_AGENT_ID = "default";
    String DEFAULT_AGENT_NAME = "默认助手";
    String DEFAULT_SYSTEM_PROMPT = "你是一个简洁的中文技术助手，每次回答不超过三句话。";

    /**
     * 新建会话；标题取首句前 30 字。返回会话 id（UUID）。
     *
     * 会话只保存 agent_id 引用（不复制人设内容），每轮调 LLM 前经 findBinding 实时组装——
     * DSH 的 recompose 语义：改 agent 模板 → 引用它的会话下一轮立即跟随；
     * 中途换 agent = switchAgent 改引用，历史不动。
     *
     * @param agentId             绑定的 agent，null/空 → 内置 default
     * @param systemPromptOverride 会话级人设覆盖，null/空 → 用 agent 的；切换 agent 时被清除
     * @param userId              归属用户（创建时定型，之后不可变）——多用户边界的第一条：会话知道主人是谁
     */
    String createSession(String firstQuestion, String agentId, String systemPromptOverride, String userId);

    /**
     * 切换会话绑定的 agent（DSH agentPreset.select 的落地点）：只改引用，历史/消息原地不动，
     * 下一轮 findBinding 即按新 agent 组装。会话级 system_prompt 覆盖同时清空——
     * 否则覆盖优先级最高，换了 agent 也不生效（切换的意图就是换人设）。
     * 返回是否命中（false = 会话不存在）。
     */
    boolean switchAgent(String sessionId, String agentId);

    /** 会话归属者（user_id）；会话不存在返回 null——归属校验专用（比 getSession 轻量）。 */
    String findOwner(String sessionId);

    /** 追加事件消息（agent 切换等操作留痕；不进模型上下文、不占滑动窗口）。类型化领域事件：meta 结构由 SessionEvent.payload 决定。 */
    void appendEvent(com.study.agent.chat.domain.model.SessionEvent event);

    /** 追加用户消息（paramsSnapshot 为本轮参数快照，序列化后落库）。 */
    void appendUserMessage(String sessionId, String content, Object paramsSnapshot);

    /** 追加 AI 回复消息（带统计与 trace 原文）。 */
    void appendAssistantMessage(String sessionId, AssistantTurn turn);

    /** 会话列表（含已归档，前端分组渲染）：仅该用户的（user_id 过滤），按最近更新排序。 */
    List<SessionView> listSessions(String userId);

    /** 归档会话（软删除：数据保留，列表隐藏）。仅命中属于该用户的会话。返回是否命中。 */
    boolean archiveSession(String sessionId, String userId);

    /** 恢复归档会话。仅命中属于该用户的会话。返回是否命中。 */
    boolean restoreSession(String sessionId, String userId);

    /**
     * 取会话生效的人设提示词：会话级覆盖 > agent 模板。
     * 会话不存在返回 null（调用方兜底）。
     */
    String findSystemPrompt(String sessionId);

    /**
     * 会话当前的 agent 绑定 + 生效人设（一条 SQL 拿齐，切换/续轮共用）。
     * 会话不存在返回 null。
     */
    AgentBinding findBinding(String sessionId);

    /** 会话的 agent 绑定视图：agentId 为落库引用；agentName 取自 agent 表（agent 行缺失时回退 agentId）；
     *  systemPrompt 为当前生效值（会话覆盖 > agent 模板 > 内置默认）。 */
    record AgentBinding(String agentId, String agentName, String systemPrompt) {
    }

    /** 取内置默认 agent 的人设（CLI 一次性问答用，不经过会话）。 */
    String findDefaultSystemPrompt();

    /**
     * 取会话最近 limit 条历史消息，按时间正序——多轮对话组装 LLM 上下文专用。
     *
     * 与 {@link #getSession} 的区别（两种读模型）：
     * - getSession 给界面：全字段（渲染消息卡片要 tokens/trace/思考过程）
     * - 本方法给 LLM：只要 role+content（对话文本），不搬大字段，SQL 直接 LIMIT 截断
     */
    List<HistoryMessage> findRecentMessages(String sessionId, int limit);

    /** 会话详情：会话信息 + 全部消息（按时间正序）。会话不存在返回 null。 */
    SessionDetail getSession(String sessionId);

    /** 会话用量汇总（token 账本读模型，实时 SUM）。会话不存在返回 null。 */
    com.study.agent.chat.domain.model.SessionUsage usageOf(String sessionId);

    /** AI 回复入库的入参（由应用服务组装，仓储不依赖领域服务类型）。paramsJson 写入 params_json 列（工具执行明细等）。 */
    record AssistantTurn(
            String content,
            String reasoning,
            String requestedModel,
            String servedModel,
            Integer promptTokens,
            Integer completionTokens,
            Integer totalTokens,
            Integer reasoningTokens,
            String finishReason,
            Integer elapsedMillis,
            String traceJson,
            String paramsJson
    ) {
    }

    /** 会话列表行。archived=true 表示已归档（软删除），列表界面隐藏但数据仍在。
     *  agentId/agentName 为当前绑定的 agent（切换后立即是新值）。 */
    record SessionView(String id, String title, java.time.LocalDateTime updatedAt, int messageCount, boolean archived,
                       String agentId, String agentName) {
    }

    /** 消息行。user 行只有 content/paramsJson；assistant 行带统计与 trace。 */
    record MessageRow(
            long id,
            String role,
            String content,
            String paramsJson,
            String reasoning,
            String requestedModel,
            String servedModel,
            Integer promptTokens,
            Integer completionTokens,
            Integer totalTokens,
            Integer reasoningTokens,
            String finishReason,
            Integer elapsedMillis,
            String traceJson,
            java.time.LocalDateTime createdAt
    ) {
    }

    /** 会话详情：头部 + 消息。 */
    record SessionDetail(SessionView session, List<MessageRow> messages, String systemPrompt) {
    }

    /**
     * 历史消息的最小形状：只要 role + content——组装 LLM messages 数组所需的一切。
     * reasoning（思考过程）与 trace（协议原文）是给人看的，不回传给模型。
     */
    record HistoryMessage(String role, String content) {
    }
}
