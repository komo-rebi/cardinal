package com.study.agent.llm;

/**
 * Port：向某个 LLM 端点发起一次补全请求（design.md 的 ChatClient 契约）。
 *
 * 领域隔离规则：调用方只依赖本接口，不依赖任何实现类；
 * 实现由 composition root（Main）在启动时装配。
 * 第一实现：OpenAiCompatChatClient（DeepSeek 等 OpenAI 兼容端点）。
 */
public interface ChatClient {

    /** 发起一次补全请求，返回 assistant 消息（含 token 用量）。同步阻塞，失败抛 RuntimeException。 */
    ChatResponse complete(ChatRequest request);
}
