package com.cardinal.agent.chat.domain.model.valueobj;

import java.util.List;

/**
 * 值对象（sealed 两类）：模型的一次返回，只有两种可能——说话，或点单。
 *
 * 【为什么是两类】这是领域里少有的"值得拆成两个类"的地方：两种返回的后续行为完全不同——
 * TextAnswer 意味着本轮结束；ToolCallRequest 意味着要去执行工具再回来。行为不同 → 分家，
 * 用 sealed 接口统一抽象：调用方拿到手是同一个类型，switch 穷举编译器把关（拆而不散）。
 *
 * 【关键认知】模型不执行代码，它只是"点单"（报出想调的工具名和参数）；执行权永远在我们手里。
 */
public sealed interface LlmResponse permits LlmResponse.TextAnswer, LlmResponse.ToolCallRequest {

    /**
     * 第一类：模型说话了（正文）。出现它 = 本轮提问有答案，工具循环结束。
     *
     * @param reasoningContent 思考过程（推理模型才有，无则 null；不回填进 messages，仅展示）
     */
    record TextAnswer(String content, String reasoningContent) implements LlmResponse {
    }

    /**
     * 第二类：模型点单（想调工具）。一张单可能包含多个调用（并列执行）。
     */
    record ToolCallRequest(List<ToolCall> calls) implements LlmResponse {

        public ToolCallRequest {
            calls = List.copyOf(calls);
        }
    }
}
