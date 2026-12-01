package com.cardinal.agent.chat.adapter.llm;

import com.cardinal.agent.chat.domain.model.entity.LlmChannel;
import com.cardinal.agent.chat.domain.port.ChatClient;
import org.springframework.stereotype.Component;

import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * ChatClient 工厂：按渠道缓存协议适配器实例——多渠道时代的 ChatClient 获取入口。
 *
 * 【为什么需要工厂】单渠道时代 ChatClient 是单例 Bean（装配根按 llm.protocol 建一只）；
 * 多渠道后每个渠道可能不同端点/协议/key，client 必须按渠道各建一只，请求时取用。
 *
 * 【缓存键】渠道 id + 连接配置摘要：渠道编辑了端点/key 后自动换新实例（旧实例留在
 * map 里直到进程重启——数量级为个位数，不值得做淘汰）。
 */
@Component
public class ChatClientFactory {

    private final Map<String, ChatClient> cache = new ConcurrentHashMap<>();

    /** 取该渠道的 client（无则按协议新建并缓存）。 */
    public ChatClient forChannel(LlmChannel channel) {
        String key = channel.id() + "|" + channel.endpoint().hashCode();
        return cache.computeIfAbsent(key, k -> create(channel));
    }

    private ChatClient create(LlmChannel channel) {
        return switch (channel.protocol()) {
            case "anthropic" -> new AnthropicChatClient(channel.endpoint());
            default -> new OpenAiCompatChatClient(channel.endpoint());
        };
    }
}
