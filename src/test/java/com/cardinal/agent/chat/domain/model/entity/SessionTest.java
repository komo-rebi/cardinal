package com.cardinal.agent.chat.domain.model.entity;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.List;

import com.cardinal.agent.chat.domain.model.valueobj.ChatMessage;
import com.cardinal.agent.chat.domain.model.valueobj.LlmResponse;
import com.cardinal.agent.chat.domain.model.valueobj.LoopPolicy;
import com.cardinal.agent.chat.domain.model.valueobj.ToolCall;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import com.cardinal.agent.chat.domain.model.entity.SessionNode.LlmCall;
import com.cardinal.agent.chat.domain.model.entity.SessionNode.ToolResult;
import com.cardinal.agent.chat.domain.model.entity.SessionNode.UserInput;

/**
 * Session 领域单测：append 不变量、parent 链回溯、投影映射与窗口截断。
 * 纯领域：不拉 Spring、不碰 Jackson/SQL——投影正确性的唯一真源是内存投影（本类就是它的验收）。
 */
class SessionTest {

    private static final String SID = "s1";

    private static Session emptySession() {
        return Session.of(SID, "agent-1", List.of(), null);
    }

    // ---- append 不变量 ----

    @Test
    @DisplayName("不变量①：parentId 不在树中 → IllegalArgumentException（树上不许悬空节点）")
    void append_rejectsMissingParent() {
        Session session = emptySession();
        assertThatThrownBy(() -> session.appendUserInput("ghost", "再来一条"))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("ghost");
    }

    @Test
    @DisplayName("不变量②：append 后 leaf 原子推进（首条挂树根，此后链式挂 leaf）")
    void append_advancesLeaf() {
        Session session = emptySession();
        assertThat(session.leaf()).isNull();

        UserInput u1 = session.appendUserInput(null, "第一条");
        assertThat(u1.nodeId()).isNotBlank();
        assertThat(u1.parentId()).isNull();
        assertThat(session.leaf()).isEqualTo(u1.nodeId());

        SessionNode.LlmCall a1 = session.appendLlmCall(u1.nodeId(),
                new LlmResponse.TextAnswer("回复", null), null, null);
        assertThat(session.leaf()).isEqualTo(a1.nodeId());
        assertThat(session.nodes()).extracting(SessionNode::nodeId).containsExactly(u1.nodeId(), a1.nodeId());
    }

    @Test
    @DisplayName("不变量③：工具结果只能挂模型调用(点单)或另一条工具结果后面")
    void appendToolResult_rejectsIllegalParent() {
        Session session = emptySession();
        UserInput u1 = session.appendUserInput(null, "问");

        // 挂用户输入下 = 非法（协议上结果必须挂在点单下面）
        assertThatThrownBy(() -> session.appendToolResult(u1.nodeId(), "call_1", "calc", "{}", "4", false))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("工具结果");

        // 正确链：点单 → 结果（合法）
        LlmCall stub = session.appendLlmCall(u1.nodeId(),
                new LlmResponse.ToolCallRequest(List.of(new ToolCall("call_1", "calc", "{}"))), null, null);
        ToolResult r1 = session.appendToolResult(stub.nodeId(), "call_1", "calc", "{}", "4", false);
        assertThat(session.leaf()).isEqualTo(r1.nodeId());
    }

    // ---- 投影：三类节点 → 协议消息 ----

    @Test
    @DisplayName("投影：完整工具轮链（输入→点单→结果→正文）映射为协议消息序列")
    void project_mapsToolRound() {
        Session session = emptySession();
        UserInput u1 = session.appendUserInput(null, "天气如何");
        LlmCall stub = session.appendLlmCall(u1.nodeId(),
                new LlmResponse.ToolCallRequest(List.of(new ToolCall("call_1", "weather", "{\"city\":\"北京\"}"))),
                null, null);
        session.appendToolResult(stub.nodeId(), "call_1", "weather", "{\"city\":\"北京\"}", "晴", false);
        session.appendLlmCall(session.leaf(), new LlmResponse.TextAnswer("北京晴", null), null, null);

        List<ChatMessage> messages = session.projectToMessages(LoopPolicy.defaults());

        assertThat(messages).containsExactly(
                ChatMessage.user("天气如何"),
                ChatMessage.assistantToolCalls(List.of(new ToolCall("call_1", "weather", "{\"city\":\"北京\"}"))),
                ChatMessage.toolResult("call_1", "晴"),
                ChatMessage.assistant("北京晴"));
    }

    @Test
    @DisplayName("投影：带思考过程的正文保留 reasoning（推理模型展示用）")
    void project_keepsReasoning() {
        Session session = emptySession();
        UserInput u1 = session.appendUserInput(null, "问");
        session.appendLlmCall(u1.nodeId(), new LlmResponse.TextAnswer("答", "想了一下"), null, null);

        assertThat(session.projectToMessages(LoopPolicy.defaults()))
                .containsExactly(ChatMessage.user("问"), ChatMessage.assistant("答"));
        // reasoning 在节点上（落库 reasoning 列），不进投影（协议里 system/user/assistant 才是消息）
        assertThat(((LlmCall) session.nodes().get(1)).response())
                .isEqualTo(new LlmResponse.TextAnswer("答", "想了一下"));
    }

    // ---- 分支：树上其它分支不进上下文 ----

    @Test
    @DisplayName("分支：同一条用户输入下两次模型调用，投影只走活跃路径（leaf 所在链）")
    void project_followsActivePathOnly() {
        Session session = emptySession();
        UserInput u1 = session.appendUserInput(null, "问");
        session.appendLlmCall(u1.nodeId(), new LlmResponse.TextAnswer("第一次回答", null), null, null); // 分支 A（废弃）
        session.appendLlmCall(u1.nodeId(), new LlmResponse.TextAnswer("重新生成的回答", null), null, null); // 分支 B（leaf）

        List<ChatMessage> messages = session.projectToMessages(LoopPolicy.defaults());

        assertThat(messages).containsExactly(
                ChatMessage.user("问"), ChatMessage.assistant("重新生成的回答"));
    }

    // ---- 滑动窗口：按完整轮截断 ----

    @Test
    @DisplayName("截断：窗口起点切进工具链中间时回退到最近的用户输入（配对不被截散）")
    void window_retreatsToUserBoundary() {
        // 构造：u1,a1,[u2,点单,结果,a2],u3..u11 成对 = 24 条投影消息，窗口 20 → 回退到 u2
        Session session = emptySession();
        session.appendUserInput(null, "q1");
        session.appendLlmCall(session.leaf(), new LlmResponse.TextAnswer("ans1", null), null, null);
        session.appendUserInput(session.leaf(), "q2");
        LlmCall stub = session.appendLlmCall(session.leaf(),
                new LlmResponse.ToolCallRequest(List.of(new ToolCall("call_2", "calc", "{}"))), null, null);
        session.appendToolResult(stub.nodeId(), "call_2", "calc", "{}", "r2", false);
        session.appendLlmCall(session.leaf(), new LlmResponse.TextAnswer("ans2", null), null, null);
        for (int i = 3; i <= 11; i++) {
            session.appendUserInput(session.leaf(), "q" + i);
            session.appendLlmCall(session.leaf(), new LlmResponse.TextAnswer("ans" + i, null), null, null);
        }

        List<Session.Projected> projected = session.projectWithIds(new LoopPolicy(5, 20));

        assertThat(projected).hasSize(22);
        assertThat(projected.get(0).message()).isEqualTo(ChatMessage.user("q2")); // 起点 = 轮首用户输入
        // 工具配对完整：点单/结果/正文一起留下
        assertThat(projected).extracting(Session.Projected::message)
                .contains(ChatMessage.assistantToolCalls(List.of(new ToolCall("call_2", "calc", "{}"))),
                        ChatMessage.toolResult("call_2", "r2"),
                        ChatMessage.assistant("ans2"));
    }

    // ---- projectWithIds：消息与树坐标同源 ----

    @Test
    @DisplayName("projectWithIds 与 projectToMessages 同源：消息序列与 nodeId 序列一一对应")
    void projectWithIds_staysAligned() {
        Session session = emptySession();
        session.appendUserInput(null, "问");
        session.appendLlmCall(session.leaf(), new LlmResponse.TextAnswer("答", null), null, null);

        List<ChatMessage> plain = session.projectToMessages(LoopPolicy.defaults());
        List<Session.Projected> withIds = session.projectWithIds(LoopPolicy.defaults());

        assertThat(withIds).extracting(Session.Projected::message).containsExactlyElementsOf(plain);
        assertThat(withIds).extracting(Session.Projected::nodeId)
                .containsExactly(session.nodes().get(0).nodeId(), session.nodes().get(1).nodeId());
    }
}
