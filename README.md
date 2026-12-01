# Cardinal

**A self-built AI Agent workbench & harness in Java.** 把任意大模型变成能干活、能持久、可观测的智能体工作台。

> Cardinal 是我自研的 Agent 框架与工作台（Java 17 / Spring Boot 3 / DDD 六边形架构）。它的设计吸收了 [pi](https://github.com/badlogic/pi-mono) 与 [norma](https://github.com/Autumn-27)（已停止维护，感谢原作者 Autumn-27）等优秀开源 harness 的思想，并用 Java 生态独立实现与演进。

## 它解决什么问题

大多数「Agent demo」死在三件事上：**换个模型就重写**、**工具调用不可观测**、**会话不可恢复**。Cardinal 从第一天就把这三件事当架构问题解：

| 能力 | 说明 |
|---|---|
| **多通道模型网关** | Anthropic / OpenAI 兼容双协议适配器，通道（base_url/protocol/api_key/models）入库管理，运行时热切换——智谱、火山、DeepSeek、Claude 一个后台全管 |
| **Agent Loop** | domain 层 `LoopPolicy` 驱动的工具循环：思考 → 工具调用 → 结果回灌 → 终止判定，每一步可审计 |
| **工具系统** | `Tool`/`ToolRegistry` 端口-适配器设计，工具定义持久化到 Postgres，运行时注册/启停，内置计算器/地理编码/HTTP 请求/天气等示例工具 |
| **会话树** | `Session`/`SessionNode` 树状会话模型（支持分叉/重放），全量事件与调用链（`LlmCallTrace`）落库，Usage 计量到节点 |
| **可视化工作台** | Vue 3 无构建前端（vendor 全本地化）：流式渲染、调用链重组视图（chunks 攒回完整 message）、工具区紧凑化叙事流、架构自省页 |
| **DDD 六边形** | domain/application/adapter/interfaces 严格分层，Jackson 等技术细节不渗入领域层——框架本身就是架构教学 |

## 快速开始

```bash
# 依赖：JDK 17、Maven、Postgres
cp .env.example .env        # 填入至少一个 LLM 通道的 key
mvn spring-boot:run         # 打开 http://localhost:8080
```

## 架构

```
interfaces (REST + 静态工作台)
     │
application (ChatAppService · ChatEvent · TimelineCollector)
     │
domain  ── Agent · Session/SessionNode · LoopPolicy · Tool/ToolRegistry(port)
     │        LlmChannel · LlmCallTrace · Usage
     │
adapter ── llm: AnthropicChatClient / OpenAiCompatChatClient
            tool: Calculator / Geocode / Http / Weather ...
            persistence: Postgres × (agent/session/channel/tool/user)
```

## 设计思想与致谢（Design Provenance）

Cardinal 的 agent loop、上下文与会话树设计研究了以下开源项目：

- **pi**（badlogic/pi-mono）——对话式 coding agent 的 loop/compaction/skill 设计
- **norma**（Autumn-27，v0.4.3 后停止维护）——Java/Go 侧 harness 的权限与工具管线思想

Cardinal 没有复用它们的代码，是独立的 Java 实现；感谢这些项目公开的设计与文档。

## Roadmap

- [ ] 权限管线：借鉴 norma 的 allow/deny/ask 分级与 fail-closed 工具工厂
- [ ] 生命周期 hooks（PreToolUse/PostToolUse/Stop）
- [ ] Subagent 与多智能体协调（coordinator 模式）
- [ ] MCP（Model Context Protocol）客户端与服务端
- [ ] 上下文压缩（MicroCompact / AutoCompact 边界摘要）
- [ ] Skill 系统：SKILL.md 指令包按需注入

## License

MIT
