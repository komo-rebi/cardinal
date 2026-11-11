package com.study.agent.chat.domain.model;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.time.LocalDateTime;
import java.util.List;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import com.study.agent.chat.domain.model.SessionEntry.Draft;
import com.study.agent.chat.domain.model.SessionEntry.Payload;
import com.study.agent.chat.domain.model.SessionEntry.Type;

/**
 * SessionTree 领域单测：append 不变量、pathFromLeaf 回溯、projectToMessages 投影与截断。
 * 纯领域：不拉 Spring、不碰 Jackson/SQL——投影正确性的唯一真源是内存投影（本类就是它的验收）。
 */
class SessionTreeTest {

    private static final String SID = "s1";

    // ---- 构造辅助：直接建领域条目（模拟 Port.loadEntries 的产出）----

    private static SessionEntry e(String id, String parent, Type type, String content, Payload payload) {
        return new SessionEntry(id, parent, type, content, payload, LocalDateTime.now());
    }

    private static Draft draft(Type type, String content) {
        return Draft.simple(type, SID, content, null, null);
    }

    private static SessionTree treeOf(SessionEntry... entries) {
        String leaf = entries.length == 0 ? null : entries[entries.length - 1].entryId();
        return SessionTree.of(SID, List.of(entries), leaf);
    }

    // ---- append 不变量 ----

    @Test
    @DisplayName("append 不变量①：parent 不在树中 → IllegalArgumentException（树上不许悬空节点）")
    void append_rejectsMissingParent() {
        SessionTree tree = treeOf(e("u1", null, Type.USER, "你好", Payload.absent()));
        assertThatThrownBy(() -> tree.append("ghost", draft(Type.USER, "再来一条")))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("ghost");
    }

    @Test
    @DisplayName("append 不变量②：返回新 entryId 并推进 leaf（空树树根可挂，链式追加 leaf 恒指最新）")
    void append_returnsNewIdAndAdvancesLeaf() {
        SessionTree tree = SessionTree.of(SID, List.of(), null); // 新会话：空树
        assertThat(tree.leaf()).isNull();

        String id1 = tree.append(null, draft(Type.USER, "第一条"));
        assertThat(id1).isNotBlank();
        assertThat(tree.leaf()).isEqualTo(id1); // leaf 推进到新事实

        String id2 = tree.append(id1, draft(Type.ASSISTANT, "回复"));
        assertThat(id2).isNotEqualTo(id1);
        assertThat(tree.leaf()).isEqualTo(id2);
        assertThat(tree.entries()).extracting(SessionEntry::entryId)
                .containsExactly(id1, id2); // 树上可寻址
    }

    @Test
    @DisplayName("append 防呆：draft.sessionId 与树身份不符 → IllegalArgumentException")
    void append_rejectsForeignSession() {
        SessionTree tree = SessionTree.of(SID, List.of(), null);
        Draft foreign = new Draft(null, "other-session", Type.USER, "x", null, null,
                null, null, null, null, null, null, null, null, null, null);
        assertThatThrownBy(() -> tree.append(null, foreign))
                .isInstanceOf(IllegalArgumentException.class);
    }

    // ---- pathFromLeaf：leaf→根回溯 ----

    @Test
    @DisplayName("pathFromLeaf：线性工具轮链按 leaf→根回溯（含 EVENT，树上事实完整）")
    void pathFromLeaf_walksLeafToRoot() {
        // 线性链：u1 ← tc1 ← tr1 ← a1（退化树）
        SessionTree tree = treeOf(
                e("u1", null, Type.USER, "问", Payload.absent()),
                e("tc1", "u1", Type.TOOL_CALL, "", Payload.ofToolCalls(
                        List.of(new ToolCall("call_1", "calc", "{}")))),
                e("tr1", "tc1", Type.TOOL_RESULT, "4", Payload.ofToolCallId("call_1")),
                e("a1", "tr1", Type.ASSISTANT, "答", Payload.absent()));
        // 前面再挂一条事件（占树位不进投影），leaf 推进到事件
        String evId = tree.append("a1", draft(Type.EVENT, "切换 Agent"));
        assertThat(tree.leaf()).isEqualTo(evId);

        List<SessionEntry> path = tree.pathFromLeaf();
        assertThat(path).extracting(SessionEntry::entryId)
                .containsExactly(evId, "a1", "tr1", "tc1", "u1"); // 回溯序：leaf→根
    }

    @Test
    @DisplayName("pathFromLeaf：空树返回空列表（新会话无消息）")
    void pathFromLeaf_emptyTreeIsEmpty() {
        assertThat(SessionTree.of(SID, List.of(), null).pathFromLeaf()).isEmpty();
    }

    // ---- projectToMessages：映射 + 脏数据防御 ----

    @Test
    @DisplayName("投影：EVENT 跳过、存根/结果按载荷重建协议（配对完整）、正序输出")
    void projectToMessages_mapsByType() {
        SessionTree tree = treeOf(
                e("u1", null, Type.USER, "天气如何", Payload.absent()),
                e("a1", "u1", Type.ASSISTANT, "需要查一下", Payload.absent()),
                e("ev1", "a1", Type.EVENT, "切换 Agent", Payload.absent()), // 留痕：跳过
                e("u2", "ev1", Type.USER, "北京呢", Payload.absent()),
                e("tc1", "u2", Type.TOOL_CALL, "", Payload.ofToolCalls(
                        List.of(new ToolCall("call_1", "weather", "{\"city\":\"北京\"")))),
                e("tr1", "tc1", Type.TOOL_RESULT, "晴", Payload.ofToolCallId("call_1")),
                e("a2", "tr1", Type.ASSISTANT, "北京晴", Payload.absent()));

        List<ChatMessage> messages = tree.projectToMessages(TurnPolicy.defaults());

        assertThat(messages).hasSize(6); // EVENT 不进投影也不占窗口名额
        assertThat(messages.get(0)).isEqualTo(ChatMessage.user("天气如何"));
        assertThat(messages.get(1)).isEqualTo(ChatMessage.assistant("需要查一下"));
        assertThat(messages.get(2)).isEqualTo(ChatMessage.user("北京呢"));
        assertThat(messages.get(3).role()).isEqualTo(ChatMessage.Role.ASSISTANT);
        assertThat(messages.get(3).toolCalls()).extracting(ToolCall::id).containsExactly("call_1");
        assertThat(messages.get(4)).isEqualTo(ChatMessage.toolResult("call_1", "晴"));
        assertThat(messages.get(5)).isEqualTo(ChatMessage.assistant("北京晴"));
    }

    @Test
    @DisplayName("投影脏数据防御：无载荷存根退化为 assistant；无 toolCallId 结果被跳过")
    void projectToMessages_degradesOnDirtyPayload() {
        SessionTree tree = treeOf(
                e("u1", null, Type.USER, "问", Payload.absent()),
                e("tc1", "u1", Type.TOOL_CALL, "模型点单", Payload.absent()), // 载荷丢失
                e("tr1", "tc1", Type.TOOL_RESULT, "结果", Payload.absent())); // 挂接丢失
        List<ChatMessage> messages = tree.projectToMessages(TurnPolicy.defaults());

        assertThat(messages).hasSize(2); // u1 + 退化后的 tc1；tr1 被跳过
        assertThat(messages.get(1)).isEqualTo(ChatMessage.assistant("模型点单"));
    }

    // ---- projectWithIds：投影与树坐标同源（前端"模型看到了什么"高亮的真源）----

    @Test
    @DisplayName("projectWithIds 与 projectToMessages 同源：消息序列与 entryId 序列一一对应（EVENT 不占位，脏数据跳过同步）")
    void projectWithIds_staysAlignedWithProjectToMessages() {
        SessionTree tree = treeOf(
                e("u1", null, Type.USER, "天气如何", Payload.absent()),
                e("a1", "u1", Type.ASSISTANT, "需要查一下", Payload.absent()),
                e("ev1", "a1", Type.EVENT, "切换 Agent", Payload.absent()), // 留痕：两边都不进
                e("tc1", "ev1", Type.TOOL_CALL, "模型点单", Payload.absent()), // 脏存根：退化但保留坐标
                e("tr1", "tc1", Type.TOOL_RESULT, "结果", Payload.absent()), // 脏结果：两边都跳过
                e("a2", "tr1", Type.ASSISTANT, "答", Payload.absent()));

        List<ChatMessage> plain = tree.projectToMessages(TurnPolicy.defaults());
        List<SessionTree.ProjectedMessage> withIds = tree.projectWithIds(TurnPolicy.defaults());

        assertThat(withIds).extracting(SessionTree.ProjectedMessage::message)
                .containsExactlyElementsOf(plain); // 两个出口永不脱节
        assertThat(withIds).extracting(SessionTree.ProjectedMessage::entryId)
                .containsExactly("u1", "a1", "tc1", "a2"); // ev1/tr1 被同步排除；tc1 退化但坐标保留
    }

    @Test
    @DisplayName("projectWithIds 滑窗截断与消息同步：窗口回退到轮首 USER，entryIds 只含留下的条目")
    void projectWithIds_windowTruncatesInSync() {
        // 复用完整轮截断场景：24 条超 20 → 回退到 u2，留 22 条
        java.util.List<SessionEntry> rows = new java.util.ArrayList<>();
        rows.add(e("u1", null, Type.USER, "q1", Payload.absent()));
        rows.add(e("a1", "u1", Type.ASSISTANT, "ans1", Payload.absent()));
        String parent = "a1";
        rows.add(e("u2", parent, Type.USER, "q2", Payload.absent()));
        rows.add(e("tc2", "u2", Type.TOOL_CALL, "", Payload.ofToolCalls(
                List.of(new ToolCall("call_2", "calc", "{}")))));
        rows.add(e("tr2", "tc2", Type.TOOL_RESULT, "r2", Payload.ofToolCallId("call_2")));
        rows.add(e("a2", "tr2", Type.ASSISTANT, "ans2", Payload.absent()));
        parent = "a2";
        for (int i = 3; i <= 11; i++) {
            rows.add(e("u" + i, parent, Type.USER, "q" + i, Payload.absent()));
            parent = "u" + i;
            rows.add(e("a" + i, parent, Type.ASSISTANT, "ans" + i, Payload.absent()));
            parent = "a" + i;
        }
        SessionTree tree = SessionTree.of(SID, rows, "a11");

        List<SessionTree.ProjectedMessage> withIds = tree.projectWithIds(new TurnPolicy(5, 20));
        List<String> ids = withIds.stream().map(SessionTree.ProjectedMessage::entryId).toList();

        assertThat(ids).hasSize(22);
        assertThat(ids.get(0)).isEqualTo("u2"); // 被截掉的 u1/a1 不在投影坐标里
        assertThat(ids).containsSubsequence("u2", "tc2", "tr2", "a2"); // 工具轮坐标完整
        assertThat(ids).doesNotContain("u1", "a1");
    }

    // ---- projectToMessages：滑动窗口按完整轮截断（配对不截散）----

    @Test
    @DisplayName("截断：窗口起点切进工具轮中间时回退到最近的 USER 行（配对完整保留）")
    void projectToMessages_windowRetreatsToUserBoundary() {
        // 序列：u1,a1, [u2,tc2,tr2,a2], u3..u11 成对 —— 共 24 条，窗口 20 → start=4 落在 tr2（工具结果行）上
        java.util.List<SessionEntry> rows = new java.util.ArrayList<>();
        rows.add(e("u1", null, Type.USER, "q1", Payload.absent()));
        rows.add(e("a1", "u1", Type.ASSISTANT, "ans1", Payload.absent()));
        String parent = "a1";
        rows.add(e("u2", parent, Type.USER, "q2", Payload.absent()));
        rows.add(e("tc2", "u2", Type.TOOL_CALL, "", Payload.ofToolCalls(
                List.of(new ToolCall("call_2", "calc", "{}")))));
        rows.add(e("tr2", "tc2", Type.TOOL_RESULT, "r2", Payload.ofToolCallId("call_2")));
        rows.add(e("a2", "tr2", Type.ASSISTANT, "ans2", Payload.absent()));
        parent = "a2";
        for (int i = 3; i <= 11; i++) {
            rows.add(e("u" + i, parent, Type.USER, "q" + i, Payload.absent()));
            parent = "u" + i;
            rows.add(e("a" + i, parent, Type.ASSISTANT, "ans" + i, Payload.absent()));
            parent = "a" + i;
        }
        SessionTree tree = SessionTree.of(SID, rows, "a11");

        List<ChatMessage> messages = tree.projectToMessages(new TurnPolicy(5, 20));
        // 24 条 > 20 → start=4（tr2，轮中间）→ 回退到 u2（index 2）→ 窗口 = u2..a11，共 22 条
        assertThat(messages).hasSize(22);
        assertThat(messages.get(0)).isEqualTo(ChatMessage.user("q2")); // 起点是轮首 USER
        // 工具配对完整：tc2/tr2/a2 一起留下，不会被截散
        assertThat(messages).contains(
                ChatMessage.assistantToolCalls(List.of(new ToolCall("call_2", "calc", "{}"))),
                ChatMessage.toolResult("call_2", "r2"),
                ChatMessage.assistant("ans2"));
    }

    @Test
    @DisplayName("截断：整轮对齐时窗口恰好 maxMessages 条，起点为 USER")
    void projectToMessages_windowExactRoundBoundary() {
        // 8 个工具轮 × 每轮 4 条（user+存根+结果+assistant）= 32 条，窗口 20 → start=12 = 第 4 轮 user
        java.util.List<SessionEntry> rows = new java.util.ArrayList<>();
        String parent = null;
        for (int i = 1; i <= 8; i++) {
            rows.add(e("u" + i, parent, Type.USER, "q" + i, Payload.absent()));
            rows.add(e("tc" + i, "u" + i, Type.TOOL_CALL, "", Payload.ofToolCalls(
                    List.of(new ToolCall("call_" + i, "calc", "{}")))));
            rows.add(e("tr" + i, "tc" + i, Type.TOOL_RESULT, "r" + i, Payload.ofToolCallId("call_" + i)));
            rows.add(e("a" + i, "tr" + i, Type.ASSISTANT, "ans" + i, Payload.absent()));
            parent = "a" + i;
        }
        SessionTree tree = SessionTree.of(SID, rows, "a8");

        List<ChatMessage> messages = tree.projectToMessages(new TurnPolicy(5, 20));
        assertThat(messages).hasSize(20);
        assertThat(messages.get(0)).isEqualTo(ChatMessage.user("q4")); // 截掉前 3 轮，起点为整轮 USER
        assertThat(messages.get(1).toolCalls()).extracting(ToolCall::id).containsExactly("call_4");
    }

    // ---- 投影对齐验证：与上一单 ChatAppService.buildContext（工作区改造前语义）逐条对齐 ----

    @Test
    @DisplayName("投影对齐：同输入序列改造前后产出相同上下文（黄金用例，人肉推演旧实现输出）")
    void projectToMessages_alignsWithLegacySemantics() {
        // 输入序列（时间正序）：user → assistant → EVENT → user → 存根(2 calls) → 结果×2 → assistant
        // 旧实现（buildContext）会产出：
        //   [user, assistant, user, assistantToolCalls(2), toolResult(call_1), toolResult(call_2), assistant]
        SessionTree tree = treeOf(
                e("u1", null, Type.USER, "算一下 2+2 和 3+3", Payload.absent()),
                e("a1", "u1", Type.ASSISTANT, "我来算", Payload.absent()),
                e("ev1", "a1", Type.EVENT, "切换 Agent", Payload.absent()),
                e("u2", "ev1", Type.USER, "再算 4+4", Payload.absent()),
                e("tc1", "u2", Type.TOOL_CALL, "", Payload.ofToolCalls(List.of(
                        new ToolCall("call_1", "calc", "{\"x\":2}"),
                        new ToolCall("call_2", "calc", "{\"x\":3}")))),
                e("tr1", "tc1", Type.TOOL_RESULT, "4", Payload.ofToolCallId("call_1")),
                e("tr2", "tr1", Type.TOOL_RESULT, "6", Payload.ofToolCallId("call_2")),
                e("a2", "tr2", Type.ASSISTANT, "2+2=4，3+3=6", Payload.absent()));

        List<ChatMessage> messages = tree.projectToMessages(TurnPolicy.defaults());

        // 黄金期望（旧语义逐条推演，非复制实现）
        assertThat(messages).containsExactly(
                ChatMessage.user("算一下 2+2 和 3+3"),
                ChatMessage.assistant("我来算"),
                ChatMessage.user("再算 4+4"),
                ChatMessage.assistantToolCalls(List.of(
                        new ToolCall("call_1", "calc", "{\"x\":2}"),
                        new ToolCall("call_2", "calc", "{\"x\":3}"))),
                ChatMessage.toolResult("call_1", "4"),
                ChatMessage.toolResult("call_2", "6"),
                ChatMessage.assistant("2+2=4，3+3=6"));
    }

    // ---- SessionEntry.Type：与存储两列的对齐 ----

    @Test
    @DisplayName("Type.fromStorage：message+assistant 有点单载荷 → TOOL_CALL，无载荷 → ASSISTANT")
    void typeFromStorage_disambiguatesStubByPayload() {
        assertThat(Type.fromStorage("message", "assistant",
                Payload.ofToolCalls(List.of(new ToolCall("c", "t", "{}"))))).isEqualTo(Type.TOOL_CALL);
        assertThat(Type.fromStorage("message", "assistant", Payload.absent())).isEqualTo(Type.ASSISTANT);
        assertThat(Type.fromStorage("message", "user", Payload.absent())).isEqualTo(Type.USER);
        assertThat(Type.fromStorage("message", "tool", Payload.absent())).isEqualTo(Type.TOOL_RESULT);
        assertThat(Type.fromStorage("event", "event", Payload.absent())).isEqualTo(Type.EVENT);
        assertThatThrownBy(() -> Type.fromStorage("message", "unknown", Payload.absent()))
                .isInstanceOf(IllegalArgumentException.class);
    }
}
