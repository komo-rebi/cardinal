package com.cardinal.agent.chat.domain.model.service;

import com.cardinal.agent.chat.domain.model.entity.Session;
import com.cardinal.agent.chat.domain.model.entity.SessionNode;
import com.cardinal.agent.chat.domain.model.valueobj.ChatMessage;
import com.cardinal.agent.chat.domain.model.valueobj.LlmResponse;
import com.cardinal.agent.chat.domain.model.valueobj.LoopPolicy;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/**
 * 领域服务：会话投影——把会话树上的既成事实翻译成"要发给模型的消息数组"。
 *
 * 【为什么是领域服务而不是聚合方法】投影横跨两个领域对象（Session 树 + LoopPolicy 窗口预算），
 * 是纯粹的转换计算：不改树、不产生事实、自身无状态。聚合管身份与树结构（Session），
 * 协议翻译归服务（本类），各管各的。
 *
 * 【投影规则】（本类注释即规格的唯一真源）
 * 1. 活跃路径：从 leaf 沿 parent 回溯到根（其它分支不进上下文），反转为时间正序；
 * 2. 节点映射：用户输入→user；模型调用·说话→assistant；模型调用·点单→assistant(tool_calls)；
 *    工具结果→tool（缺 toolCallId 的脏数据跳过——发出去协议必报错）；
 * 3. 滑动窗口按完整轮截断：窗口起点切进工具链中间时，向前回退到最近的用户输入——配对永不被截散。
 *
 * 【无状态】静态工具形态：不持有任何字段，输入（Session + LoopPolicy）决定输出，
 * 同输入必同输出——投影可随时重放（前端高亮"模型看到了什么"就是这么用的）。
 */
public final class SessionProjector {

    private SessionProjector() {
    }

    /** 纯消息形态（发给模型用）。 */
    public static List<ChatMessage> projectToMessages(Session session, LoopPolicy policy) {
        return project(session, policy).stream().map(Session.Projected::message).toList();
    }

    /** 带树坐标形态（前端高亮 + 测试断言用）。 */
    public static List<Session.Projected> project(Session session, LoopPolicy policy) {
        List<SessionNode> path = session.pathFromLeaf();
        Collections.reverse(path); // leaf→根 → 根→leaf（时间正序）

        List<Session.Projected> messages = new ArrayList<>();
        for (SessionNode node : path) {
            if (node instanceof SessionNode.UserInput u) {
                messages.add(new Session.Projected(u.nodeId(), ChatMessage.user(u.text())));
            } else if (node instanceof SessionNode.LlmCall call) {
                // 模型返回两类：说话 → assistant；点单 → assistant(tool_calls)；无返回（脏数据）→ 跳过
                if (call.response() instanceof LlmResponse.TextAnswer t) {
                    messages.add(new Session.Projected(call.nodeId(), ChatMessage.assistant(t.content())));
                } else if (call.response() instanceof LlmResponse.ToolCallRequest r) {
                    messages.add(new Session.Projected(call.nodeId(), ChatMessage.assistantToolCalls(r.calls())));
                }
            } else if (node instanceof SessionNode.ToolResult r) {
                // 脏数据（缺 toolCallId）：跳过——没有挂接点的结果发出去协议必报错
                if (r.toolCallId() != null && !r.toolCallId().isEmpty()) {
                    messages.add(new Session.Projected(r.nodeId(),
                            ChatMessage.toolResult(r.toolCallId(), r.result())));
                }
            }
        }

        // 滑动窗口（按完整轮截断）：超限时从尾部往前凑 maxContextMessages 条，
        // 窗口起点若切进工具链中间则回退到最近的用户输入
        int max = policy.maxContextMessages();
        if (messages.size() > max) {
            int start = messages.size() - max;
            while (start > 0 && messages.get(start).message().role() != ChatMessage.Role.USER) {
                start--;
            }
            messages = new ArrayList<>(messages.subList(start, messages.size()));
        }
        return messages;
    }
}
