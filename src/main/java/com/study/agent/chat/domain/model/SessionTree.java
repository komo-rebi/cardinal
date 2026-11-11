package com.study.agent.chat.domain.model;

import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import com.study.agent.chat.domain.model.SessionEntry.Draft;
import com.study.agent.chat.domain.model.SessionEntry.Payload;
import com.study.agent.chat.domain.model.SessionEntry.Type;

/**
 * 聚合根：会话树（SessionTree）——一个会话全部"既成事实"的 append-only 树 + 当前位置（leaf）。
 *
 * 【为什么存在】"上下文是什么"此前散在三处：树坐标在 Port/adapter、截断投影在 ChatAppService。
 * 本聚合把三件事收进一页：树长什么样（entries + leaf）、怎么长（append 不变量）、
 * 每次要发给模型什么（projectToMessages）。投影正确性的唯一真源在这里，
 * 不依赖 SQL 也能算对——递归 CTE 只是 adapter 可选的性能优化，不再是正确性的一部分。
 *
 * 【不变量】
 * 1. append 的 parentId 必须已在树中（null = 树根）：树上不存在悬空节点。
 * 2. append 后 leaf 恒指向最新事实：entryId 由树生成（8-hex，与存储回填同形），推进 leaf = append 的原子部分。
 * 3. 线性链是退化形态：旧数据 parent=前一行，本聚合照常工作，行为零变化。
 *
 * 【纯领域】不 import Jackson/SQL/JDBC，不做 IO：构建靠 {@link #of} 吃 Port 的加载结果，
 * 持久化由应用层拿 append 产出的 Draft 交给 Port。脏数据防御（缺载荷的存根/结果）静默降级，
 * 语义见 projectToMessages 逐条注释。
 */
public final class SessionTree {

    /** 会话 id：聚合的身份（draft 需要它落库；错误消息里可定位）。 */
    private final String sessionId;
    /** 全部条目，插入序 = 时间正序（LinkedHashMap 同时当 parent 存在性索引用）。 */
    private final Map<String, SessionEntry> byId = new LinkedHashMap<>();
    /** 当前位置指针：树上最新事实的 entryId；空树/脏指针为 null。 */
    private String leafEntryId;

    private SessionTree(String sessionId) {
        this.sessionId = sessionId;
    }

    /**
     * 工厂：从 Port 加载结果（loadEntries 的全部条目 + loadLeafEntryId 的指针）构建聚合。
     * leaf 不在树中（脏指针/回填前的旧行）按空树处理——投影得空路径，与原递归 CTE 的行为一致。
     */
    public static SessionTree of(String sessionId, List<SessionEntry> entriesInTimeOrder, String leafEntryId) {
        SessionTree tree = new SessionTree(sessionId);
        if (entriesInTimeOrder != null) {
            for (SessionEntry e : entriesInTimeOrder) {
                if (e.entryId() != null) {
                    tree.byId.put(e.entryId(), e);
                }
            }
        }
        tree.leafEntryId = leafEntryId != null && tree.byId.containsKey(leafEntryId) ? leafEntryId : null;
        return tree;
    }

    /** 当前位置（树上最新事实；空树为 null——新会话首条消息挂树根）。 */
    public String leaf() {
        return leafEntryId;
    }

    /** 全部条目快照（时间正序，防御拷贝）。 */
    public List<SessionEntry> entries() {
        return List.copyOf(byId.values());
    }

    /**
     * 追加一条既成事实：parent 必须已在树中（null = 树根），entryId 由树生成，
     * 推进 leaf 并返回新 entryId。draft 的 entryId 参数被忽略（树是真源），持久化用
     * 返回值回填：{@code store.saveEntry(draft.withEntryId(tree.append(...)))}。
     *
     * @throws IllegalArgumentException parentId 非 null 且不在树中（挂接点缺失=断链，宁可报错不写脏树）
     */
    public String append(String parentId, Draft draft) {
        if (parentId != null && !byId.containsKey(parentId)) {
            throw new IllegalArgumentException(
                    "挂接点不在树中: parentId=" + parentId + "（sessionId=" + sessionId + "）");
        }
        if (!sessionId.equals(draft.sessionId())) {
            throw new IllegalArgumentException("条目不属于本会话: draft.sessionId=" + draft.sessionId()
                    + "，树 sessionId=" + sessionId);
        }
        String entryId = newEntryId();
        SessionEntry entry = new SessionEntry(entryId, parentId, draft.entryType(),
                draft.content(), Payload.absent(), LocalDateTime.now());
        byId.put(entryId, entry);
        leafEntryId = entryId;
        return entryId;
    }

    /**
     * 从 leaf 沿 parent 回溯到根（返回顺序 = leaf→根，即回溯序）。
     * 空树/脏指针返回空列表。append-only 理论无环，防御式 depth 上限（与原 CTE 同值）。
     */
    public List<SessionEntry> pathFromLeaf() {
        List<SessionEntry> path = new ArrayList<>();
        String cursor = leafEntryId;
        int depth = 0;
        while (cursor != null && byId.containsKey(cursor) && depth++ < 1000) {
            SessionEntry e = byId.get(cursor);
            path.add(e);
            cursor = e.parentId();
        }
        return path;
    }

    /**
     * 投影：把树投影成"这一次要发给模型的 messages 视图"。
     *
     * 规则（与上一单 ChatAppService.buildContext 逐条对齐，行为零变化）：
     * 1. 取活跃路径（leaf→根）反转为时间正序——其它分支不进上下文；
     * 2. EVENT 是留痕不是对话，跳过且不占窗口名额；USER/ASSISTANT 照旧映射；
     * 3. TOOL_CALL（有点单载荷）→ assistantToolCalls；载荷缺失按脏数据退化为普通 assistant（不丢轮）；
     *    TOOL_RESULT（有挂接载荷）→ toolResult；载荷缺失按脏数据跳过（发出去协议必然报错）；
     * 4. 滑动窗口按完整轮截断：窗口起点切进轮中间（tool 结果/存根行开头）时，
     *    向前回退到最近的 USER 行——工具调用配对永不被截散。
     */
    public List<ChatMessage> projectToMessages(TurnPolicy policy) {
        return projectWithIds(policy).stream().map(ProjectedMessage::message).toList();
    }

    /** 投影结果（带树坐标）：一条要发给模型的消息 + 它来自树上哪个条目（前端高亮"模型看到了什么"用）。 */
    public record ProjectedMessage(String entryId, ChatMessage message) {
    }

    /**
     * 投影（带 entryId）：{@link #projectToMessages} 的树坐标版。映射/跳过/截断规则与后者
     * 完全同源——本方法是唯一实现，projectToMessages 委托它，保证"消息序列"与
     * "entryId 序列"永不脱节。消费方：ChatAppService.projectionOf → 前端时间线高亮 leaf 回溯链。
     */
    public List<ProjectedMessage> projectWithIds(TurnPolicy policy) {
        List<SessionEntry> path = pathFromLeaf();
        Collections.reverse(path); // leaf→根 → 根→leaf（时间正序）
        List<ProjectedMessage> messages = new ArrayList<>();
        for (SessionEntry entry : path) {
            switch (entry.entryType()) {
                case USER -> messages.add(new ProjectedMessage(entry.entryId(), ChatMessage.user(entry.content())));
                case ASSISTANT -> messages.add(new ProjectedMessage(entry.entryId(), ChatMessage.assistant(entry.content())));
                case TOOL_CALL -> {
                    if (entry.payload() != null && entry.payload().hasToolCalls()) {
                        messages.add(new ProjectedMessage(entry.entryId(),
                                ChatMessage.assistantToolCalls(entry.payload().toolCalls())));
                    } else {
                        // 脏数据（载荷缺失）：退化为普通 assistant 消息，比整轮丢失温和
                        messages.add(new ProjectedMessage(entry.entryId(), ChatMessage.assistant(entry.content())));
                    }
                }
                case TOOL_RESULT -> {
                    if (entry.payload() != null && entry.payload().toolCallId() != null
                            && !entry.payload().toolCallId().isEmpty()) {
                        messages.add(new ProjectedMessage(entry.entryId(),
                                ChatMessage.toolResult(entry.payload().toolCallId(), entry.content())));
                    }
                    // 脏数据（缺 toolCallId）：跳过——没有挂接点的结果发出去协议必报错
                }
                case EVENT -> { /* 操作留痕不进上下文，也不占滑动窗口名额 */ }
            }
        }
        // 滑动窗口（按完整轮截断）：超限时从尾部往前凑 maxMessages 条，
        // 窗口起点若切进轮中间则回退到最近的 USER 行
        int maxMessages = policy.maxMessages();
        if (messages.size() > maxMessages) {
            int start = messages.size() - maxMessages;
            while (start > 0 && messages.get(start).message().role() != ChatMessage.Role.USER) {
                start--;
            }
            messages = new ArrayList<>(messages.subList(start, messages.size()));
        }
        return messages;
    }

    /** 新条目 id：8-hex 随机（UUID 去横线前 8 位，与存储回填同形）；撞上已有 id 则重掷（概率可忽略，防御式）。 */
    private String newEntryId() {
        String id;
        do {
            id = UUID.randomUUID().toString().replace("-", "").substring(0, 8);
        } while (byId.containsKey(id));
        return id;
    }
}
