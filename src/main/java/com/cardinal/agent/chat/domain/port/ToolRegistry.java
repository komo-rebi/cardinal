package com.cardinal.agent.chat.domain.port;

import java.util.List;

/**
 * Port：工具注册表（工具管理）。
 *
 * "此刻哪些工具对模型可见"的唯一权威。ChatAppService 每次请求向它要工具集，
 * 不关心工具从哪来——来源差异（Spring Bean / 用户自定义 HTTP / 未来 MCP）被隔离在实现层，
 * 这就是 Tool 端口 + 本端口的组合价值：加一种来源，领域层零改动。
 */
public interface ToolRegistry {

    /** 当前启用的工具集（组装为运行时 Tool 实例）。 */
    List<Tool> enabledTools();
}
