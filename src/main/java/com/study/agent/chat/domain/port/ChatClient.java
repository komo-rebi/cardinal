package com.study.agent.chat.domain.port;

import com.study.agent.chat.domain.model.valueobj.LlmReply;
import com.study.agent.chat.domain.model.valueobj.LlmRequest;

/**
 * Port：模型调用（向某个 LLM 端点发起一次请求）。
 *
 * 领域隔离规则：调用方只依赖本接口，不依赖任何实现类；
 * 实现由装配根（infra.AppConfig）在启动时按协议（openai/anthropic）装配。
 * 失败语义：非 2xx / 网络 IO 失败直接抛 RuntimeException（调用失败留痕由调用方决定）。
 */
public interface ChatClient {

    /** 发起一次模型调用，返回完整产出（返回两类之一 + 计费原材料 + 协议原文）。同步阻塞。 */
    LlmReply complete(LlmRequest request);
}
