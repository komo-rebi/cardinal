package com.cardinal.agent.chat.domain.model.entity;

import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import com.cardinal.agent.chat.domain.model.entity.SessionNode.LlmCall;
import com.cardinal.agent.chat.domain.model.entity.SessionNode.ToolResult;
import com.cardinal.agent.chat.domain.model.entity.SessionNode.UserInput;
import com.cardinal.agent.chat.domain.model.service.SessionProjector;
import com.cardinal.agent.chat.domain.model.valueobj.ChatMessage;
import com.cardinal.agent.chat.domain.model.valueobj.LlmResponse;
import com.cardinal.agent.chat.domain.model.valueobj.LoopPolicy;
import com.cardinal.agent.chat.domain.model.valueobj.Usage;

/**
 * 聚合根：会话（Session）——一个会话全部"既成事实"的 append-only 树 + 当前位置（leaf）。
 *
 * 【心智模型】用户选一个 agent 发起会话，之后发生的每件事（提问 / 模型调用 / 工具结果）
 * 都作为一个节点 append 到树上，用 parentId 链成树。agentId 创建时定型、不可变。
 *
 * 【不变量】
 * 1. append 的 parentId 必须已在树中（null = 树根）：树上不存在悬空节点。
 * 2. append 后 leaf 恒指向最新事实：nodeId 由会话生成，推进 leaf = append 的原子部分。
 * 3. 工具结果必须挂在模型调用（点单）或另一条工具结果后面——协议配对，不许悬空回填。
 * 4. agentId 创建时定型：没有"切换 agent"这回事，要换人设就开新会话。
 *
 * 【投影】"这一次要发给模型什么"的唯一真源在这里：从 leaf 沿 parent 回溯到根 = 活跃路径
 * （其它分支不进上下文），按节点类型映射成协议消息数组。不依赖 SQL 也能算对——
 * 递归 CTE 只是 adapter 可选的性能优化，不再是正确性的一部分。
 *
 * 【纯领域】不 import Jackson/SQL/JDBC，不做 IO：构建靠 {@link #of} 吃仓储加载结果，
 * 持久化由应用层把 append 产出的节点交给仓储。
 */
public final class Session {

    /** 会话 id：聚合的身份。 */
    private final String id;

    /** 绑定的 agent（创建时定型，之后不可变；跨聚合只存 id，不持有 Agent 对象）。 */
    private final String agentId;

    /** 全部节点，插入序 = 时间正序（LinkedHashMap 同时当 parent 存在性索引用）。 */
    private final Map<String, SessionNode> byId = new LinkedHashMap<>();

    /** 当前位置指针：树上最新事实的 nodeId；空树/脏指针为 null。 */
    private String leafNodeId;

    private Session(String id, String agentId) {
        this.id = id;
        this.agentId = agentId;
    }

    /**
     * 工厂：从仓储加载结果（全部节点 + leaf 指针）构建聚合。
     * leaf 不在树中（脏指针）按空树处理——投影得空路径，行为与加载失败兜底一致。
     */
    public static Session of(String id, String agentId, List<SessionNode> nodes, String leafNodeId) {
        Session session = new Session(id, agentId);
        if (nodes != null) {
            for (SessionNode n : nodes) {
                if (n.nodeId() != null) {
                    session.byId.put(n.nodeId(), n);
                }
            }
        }
        session.leafNodeId = leafNodeId != null && session.byId.containsKey(leafNodeId) ? leafNodeId : null;
        return session;
    }

    // ---- 查询 ----

    public String id() {
        return id;
    }

    public String agentId() {
        return agentId;
    }

    /** 当前位置（树上最新事实；空树为 null——新会话第一条用户输入挂树根）。 */
    public String leaf() {
        return leafNodeId;
    }

    /** 全部节点快照（时间正序，防御拷贝）。 */
    public List<SessionNode> nodes() {
        return List.copyOf(byId.values());
    }

    // ---- 命令：append 产生新节点（含生成的 nodeId），leaf 原子推进；持久化由应用层负责 ----

    /**
     * 追加一条用户输入（通常挂在当前 leaf 下，即树根或上一轮的终点）。
     *
     * @return 新节点（nodeId 已生成、parentId 已挂接）；应用层拿它去落库
     * @throws IllegalArgumentException parentId 不在树中（挂接点缺失=断链，宁可报错不写脏树）
     */
    public UserInput appendUserInput(String parentId, String text) {
        UserInput node = new UserInput(newNodeId(), requireParent(parentId), text, LocalDateTime.now());
        return commit(node);
    }

    /**
     * 追加一次模型调用（说话或点单，两类返回见 {@link LlmResponse}）。
     * 每次调用单独计费一次：usage 只在这里出现，其它节点没有计费概念。
     *
     * @return 新节点；应用层拿它去落库
     */
    public LlmCall appendLlmCall(String parentId, LlmResponse response, Usage usage, String traceJson) {
        LlmCall node = new LlmCall(newNodeId(), requireParent(parentId), response, usage, traceJson,
                LocalDateTime.now());
        return commit(node);
    }

    /**
     * 追加一条工具结果（失败原因也作为结果回传，failed 只做标记——对模型来说都是"结果"）。
     * 不变量③：parent 必须是点单模型调用或前一条工具结果（协议配对，回填不许悬空）。
     *
     * @return 新节点；应用层拿它去落库
     */
    public ToolResult appendToolResult(String parentId, String toolCallId, String toolName,
                                       String argumentsJson, String result, boolean failed) {
        String parent = requireParent(parentId);
        if (!(byId.get(parent) instanceof LlmCall) && !(byId.get(parent) instanceof ToolResult)) {
            throw new IllegalArgumentException(
                    "工具结果只能挂在模型调用(点单)或另一条工具结果后面: parentId=" + parent
                            + "（sessionId=" + id + "）");
        }
        ToolResult node = new ToolResult(newNodeId(), parent, toolCallId, toolName, argumentsJson,
                result, failed, LocalDateTime.now());
        return commit(node);
    }

    // ---- 投影：树上事实 → 要发给模型的 messages 数组（映射规则在领域服务 SessionProjector）----

    /**
     * 投影（由领域服务执行）：活跃路径 + 节点映射 + 滑窗截断，规则详见 {@link SessionProjector}。
     * 聚合只提供树与路径（pathFromLeaf）；投影是"树 → 协议消息"的转换计算，收在服务里。
     */
    public List<ChatMessage> projectToMessages(LoopPolicy policy) {
        return SessionProjector.projectToMessages(this, policy);
    }

    /** 投影结果（带树坐标）：一条要发给模型的消息 + 它来自树上哪个节点（前端高亮"模型看到了什么"用）。 */
    public record Projected(String nodeId, ChatMessage message) {
    }

    /** 投影（带 nodeId）：与 projectToMessages 同一实现（同一服务），消息序列与坐标序列永不脱节。 */
    public List<Projected> projectWithIds(LoopPolicy policy) {
        return SessionProjector.project(this, policy);
    }

    /**
     * 从 leaf 沿 parent 回溯到根（返回顺序 = leaf→根，即回溯序）。
     * 空树/脏指针返回空列表。append-only 理论无环，防御式 depth 上限。
     */
    public List<SessionNode> pathFromLeaf() {
        List<SessionNode> path = new ArrayList<>();
        String cursor = leafNodeId;
        int depth = 0;
        while (cursor != null && byId.containsKey(cursor) && depth++ < 1000) {
            SessionNode node = byId.get(cursor);
            path.add(node);
            cursor = node.parentId();
        }
        return path;
    }

    // ---- 内部 ----

    /** 挂接点校验：null = 树根合法；否则必须已在树中。 */
    private String requireParent(String parentId) {
        if (parentId == null) {
            return null;
        }
        if (!byId.containsKey(parentId)) {
            throw new IllegalArgumentException("挂接点不在树中: parentId=" + parentId + "（sessionId=" + id + "）");
        }
        return parentId;
    }

    /** 提交：入树 + 推进 leaf（原子），返回传入节点。 */
    private <T extends SessionNode> T commit(T node) {
        byId.put(node.nodeId(), node);
        leafNodeId = node.nodeId();
        return node;
    }

    /** 新节点 id：8-hex 随机（与存储回填同形）；撞上已有 id 则重掷（概率可忽略，防御式）。 */
    private String newNodeId() {
        String id;
        do {
            id = UUID.randomUUID().toString().replace("-", "").substring(0, 8);
        } while (byId.containsKey(id));
        return id;
    }
}
