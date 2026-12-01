package com.cardinal.agent.chat.domain.port;

import java.util.List;

import com.cardinal.agent.chat.domain.model.entity.SessionNode;

/**
 * Port：会话的持久化仓储（接口在领域层，实现在 adapter/persistence）。
 *
 * 【语义】领域聚合 {@link com.cardinal.agent.chat.domain.model.entity.Session} 是树的真源；
 * 本接口只做两件事：存节点（append-only 落一行 + 推进 leaf 指针）、读节点（重建聚合的原料）。
 * 树结构/投影/不变量全部在领域聚合里，仓储不做任何路径计算。
 *
 * 数据形状（嵌套 record）刻意定义在接口里：仓储的出参属于"契约的一部分"。
 */
public interface ChatSessionRepository {

    /**
     * 内置默认 agent：仅在启动 seed（agent 表 default 行）与兜底时使用。
     * 真值的唯一来源是库里的 agent 表（数据与代码分离）。
     */
    String DEFAULT_AGENT_ID = "default";
    String DEFAULT_AGENT_NAME = "默认助手";
    String DEFAULT_SYSTEM_PROMPT = "你是一个简洁的中文技术助手，每次回答不超过三句话。";

    /** 新建会话（agentId 创建时定型，之后不可变；标题取首句前 30 字）。返回会话 id（UUID）。 */
    String createSession(String firstQuestion, String agentId, String userId);

    /** 会话归属者（user_id）；会话不存在返回 null——归属校验专用。 */
    String findOwner(String sessionId);

    // ---- 会话树节点的纯持久化语义 ----

    /**
     * 持久化一个节点（所有入库动作的唯一落点）：INSERT 一行 + 推进 leaf 指针。
     * 节点 → 表列的映射是 adapter 的职责（领域节点不感知存储）。
     *
     * @param displayJson 展示附件（仅模型调用·说话节点使用）：工具执行明细/时间线等前端读模型，
     *                    存进 params_json 列。不属于领域事实，只为页面展示服务；null = 无附件。
     * @return 落库后的节点 id
     */
    String saveNode(String sessionId, SessionNode node, String displayJson);

    /**
     * 读会话的全部节点（时间正序，含所有分支）——Session.of 的构建原料。
     * 历史遗留的事件留痕行（EVENT）在这里被"链穿透"：不产出节点，但其子节点的挂接点指向上游——
     * 旧数据行为不变，新模型三类节点不受影响。
     */
    List<SessionNode> loadNodes(String sessionId);

    /** 当前位置指针。会话不存在或无消息 → null（新会话第一条用户输入挂树根）。 */
    String loadLeafNodeId(String sessionId);

    /** 显式写位置指针（回滚/分支切换的未来入口）：不 touch updated_at。 */
    void saveLeafNodeId(String sessionId, String nodeId);

    // ---- 会话管理（列表/归档/详情/用量） ----

    /** 会话列表（含已归档，前端分组渲染）：仅该用户的，按最近更新排序。 */
    List<SessionView> listSessions(String userId);

    /** 归档会话（软删除：数据保留，列表隐藏）。仅命中属于该用户的会话。返回是否命中。 */
    boolean archiveSession(String sessionId, String userId);

    /** 恢复归档会话。仅命中属于该用户的会话。返回是否命中。 */
    boolean restoreSession(String sessionId, String userId);

    /** 会话当前的 agent 绑定 + 生效人设。会话不存在返回 null。 */
    AgentBinding findBinding(String sessionId);

    /** 取会话生效人设（委托 findBinding，同一优先级）。会话不存在返回 null。 */
    String findSystemPrompt(String sessionId);

    /** 内置默认 agent 的人设（CLI 一次性问答用，不经过会话）。 */
    String findDefaultSystemPrompt();

    /** 会话详情：会话信息 + 全部消息行（按时间正序）。会话不存在返回 null。 */
    SessionDetail getSession(String sessionId);

    /** 会话用量汇总（token 账本读模型，实时 SUM）。会话不存在返回 null。 */
    com.cardinal.agent.chat.domain.model.valueobj.SessionUsage usageOf(String sessionId);

    /** 会话的 agent 绑定视图：agentId 为落库引用；agentName 取自 agent 表（行缺失回退 agentId）；
     *  systemPrompt 为生效人设（agent 模板优先，历史覆盖列兜底）。 */
    record AgentBinding(String agentId, String agentName, String systemPrompt) {
    }

    /** 会话列表行。archived=true 表示已归档（软删除）。agentId/agentName 为当前绑定的 agent。 */
    record SessionView(String id, String title, java.time.LocalDateTime updatedAt, int messageCount, boolean archived,
                       String agentId, String agentName) {
    }

    /** 消息行（前端平铺兼容的读模型）：entryId/parentId 为树坐标。 */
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

    /** 会话详情：头部 + 消息行。 */
    record SessionDetail(SessionView session, List<MessageRow> messages, String systemPrompt) {
    }
}
