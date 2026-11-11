package com.study.agent.chat.domain.port;

import java.util.List;

import com.study.agent.chat.domain.model.SessionEntry;

/**
 * Port：会话与消息的持久化仓储（仓储模式：接口在领域层，实现在外层适配器）。
 *
 * 【本单收薄】树坐标（parent/leaf）的编排已升格为领域聚合 {@link com.study.agent.chat.domain.model.SessionTree}
 * ——投影正确性的唯一真源是领域内存投影。本接口只剩纯持久化语义四个方法：
 * 存一条（saveEntry）、读全量（loadEntries）、读写当前位置指针（loadLeafEntryId/saveLeafEntryId）。
 * 递归 CTE 之类的查询优化是实现层自由，不再是契约的一部分。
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

    // ---- 会话树（pi 式 append-only 事件日志）的纯持久化语义（本 Port 的全部写读入口）----
    // 存储的是"发生的既成事实"（树），发给模型的是每次现算的投影（SessionTree.projectToMessages）。
    // 线性链是树的退化形态：parent = 前一条即为线性，行为与旧表完全一致。

    /**
     * 持久化一个条目（所有入库动作——user/assistant/tool 存根/tool 结果/event——的唯一落点）：
     * INSERT 一行 + 推进 chat_session.leaf_entry_id = 该条目（append-only 树上 leaf 永远指向最新事实）。
     * entryId 由领域树生成（{@link SessionEntry.Draft#withEntryId} 回填），实现照抄落库；
     * draft.entryId 为 null 时兜底生成（防御：正常路径领域保证有 id）。返回落库的 entryId。
     */
    String saveEntry(SessionEntry.Draft draft);

    /**
     * 读会话的全部条目（时间正序，含所有分支）——领域聚合 SessionTree.of 的构建原料。
     * 聚合自己从 leaf 沿 parent 找活跃路径；本方法不做路径计算。
     * 条目的 payload 已解析为领域结构（{@link SessionEntry.Payload}），解析失败归入无载荷（投影脏数据防御）。
     * 会话无消息 → 空列表。
     */
    List<SessionEntry> loadEntries(String sessionId);

    /** 当前位置指针（chat_session.leaf_entry_id）。会话无消息/指针缺失 → null（首条消息挂树根）。 */
    String loadLeafEntryId(String sessionId);

    /** 显式写位置指针（不 touch 会话活跃时间）：回滚/分支切换 = 改指针，树上旧分支数据天然还在（未来能力，留口）。 */
    void saveLeafEntryId(String sessionId, String entryId);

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

    /** 消息行。user 行只有 content/paramsJson；assistant 行带统计与 trace。entryId/parentId 为树坐标（旧数据为 null，前端平铺兼容）。 */
    record MessageRow(
            long id,
            String entryId,
            String parentId,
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
}
