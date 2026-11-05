# Agent Loop 面试题单（工具调用循环 · 含答案）

> 来源：2026 年学习计划 3-2「多轮点单循环」复盘。
> 用法：先遮住答案自己答，再对照；答错的回代码出处读一遍。
> 主实现：`ChatAppService.doAsk` 的 while 循环 + `Turn` 状态机。

## 一、心智模型（已确认正确）

```
第 1 跳 req:  system, user, tools 说明书
第 1 跳 res:  assistant(tool_calls: id1, id2)      ← 模型只"点单"，不执行
代码执行:     tool1.exec(params1) → result1
              tool2.exec(params2) → result2
第 2 跳 req:  system, user, assistant(tool_calls), tool(id1, result1), tool(id2, result2), tools
第 2 跳 res:  assistant("人话")                    ← toolCalls 为空 → 循环结束
```

关键点：**assistant 点单存根必须原样入史（含 tool_call_id）**——tool 结果靠 id 挂靠在它下面，上游严格校验配对，缺存根直接 400。

一句话公式：**Agent = 模型（决策函数）+ 循环（自主性来源）+ 工具（行动能力）+ 上下文（现状感知）**。

模型是"无状态的条件决策函数"：f(现状) → 下一步动作，没有目标/记忆/主动性，两次相同输入输出相同；"自主"是受约束的（只能在 tools 说明书内点单、按 JSON Schema 填参数）。真正的自主性来自 while 循环——单次决策被循环串成持续行为才像 agent。经典面试题：「Agent 的自主性来自哪里？」答案：agentic loop，不是模型本身。

## 二、8 个细节坑（描述主干时最容易漏的）

| # | 坑 | 本项目现状 |
|---|----|-----------|
| 1 | 多工具结果 = 一条 tool_call 对应一条 role=tool 消息，id 一一对应、顺序对应 | `Turn.appendResult(call.id(), result)` |
| 2 | tools 列表每跳都要重发，不是带一次永久生效 | 每次组装 `ChatRequest` 都带 `toolsForRequest` |
| 3 | 终止条件看 toolCalls 是否为空 + 必须有轮次上限（防无限点单） | `TurnPolicy.maxRounds()` |
| 4 | reasoning_content 只给人看，不回传下一轮 | `loadHistory` 只取 role+content |
| 5 | 工具抛异常：错误文本作为 tool 结果回填，不中断请求 | catch 后回填 `"工具执行失败: ..."` |
| 6 | 点单了不存在的工具：回填"未知工具+可用列表"让模型自愈 | 同上，`tool == null` 分支 |
| 7 | 持久化边界：只在整轮结束入库；中间态入库+截断会截散 tool 配对 | 库里只存 user/assistant 文本，天然避开 |
| 8 | 流式下 tool_calls 按 index 吐 delta，arguments JSON 分片攒齐才能 parse | 未做流式（ TODO ） |

## 三、分层题单（含答案）

### A. 协议基础层

**1. 四种 role 各自的职责？tool 消息和 user 消息的本质区别？**

答：system = 人设/指令，约束模型行为，不入历史库每轮现拼；user = 用户输入；assistant = 模型输出（纯文本或 tool_calls 点单）；tool = 工具执行结果回执，必须带 toolCallId。

本质区别：tool 消息是"机器回执"，靠 toolCallId 挂靠到 assistant 的点单存根上，有协议级配对约束；user 是自由的用户语义，没有任何配对要求。代码：`ChatMessage.Role` 枚举。

**2. 为什么 assistant 的 tool_calls 消息必须原样回传？不回传上游报什么？**

答：协议要求每条 role=tool 消息必须紧跟在带 tool_calls 的 assistant 消息之后，且每个 tool_call_id 都能找到出处。不回传存根，上游校验失败直接 400（OpenAI 风格报错如 "'tool' messages must follow 'tool_calls'"）。点单存根是对话的"欠条"，tool 结果是"还钱记录"，欠条不还，账本不认。

代码：`turn.appendStub(response.message().toolCalls())`。

**3. 一次返回 3 个 tool_calls，回填顺序有要求吗？靠什么字段对齐？**

答：一条 tool_call 对应一条 role=tool 消息，不能合并成一条。对齐靠 toolCallId 一一对应；顺序按点单数组顺序回填（部分厂商容忍乱序但按 id 校验，部分直接报错，保险做法是按序回填）。并行点单 = 同一条 assistant 消息里的多个 tool_calls，一次响应全给。

### B. 循环控制层

**4. 循环终止条件怎么写的？为什么要轮次上限？**

答：`while (response.message().toolCalls() 非空)`，即模型还在点单就继续（对应 finish_reason=tool_calls）。必须有轮次上限，否则：模型误解工具结果反复重试、两个工具互相触发、参数 bug 导致永远点单——后果是烧钱且请求永不返回。本项目 `TurnPolicy.maxRounds()`，达到上限 break，剩余点单不执行，已执行结果保留，日志告警。

代码：`ChatAppService` 工具轮 while 循环。

**5. 工具结果特别大（如 10MB）怎么办？截断在哪层做？**

答：回填前必须截断或摘要，否则撑爆上下文窗口、费用暴涨。截断位置两个选择：工具实现层做（工具最了解自己输出结构，可保留头部+关键字段）、回填层统一做（策略集中，但不懂各工具语义）。超长时也可以落文件/对象存储，只回填路径+摘要让模型按需取。这是 token 级上下文管理（项目目标 4）的输入之一。

**6. 多个工具能并行执行吗？什么情况必须串行？**

答：无依赖可并行（同时查北京、上海天气），有依赖必须串行——本项目 geocode→weather_forecast，后者需要前者返回的经纬度，乱序就查不了。当前代码 for 循环串行，简单安全；难点在于依赖关系无法从点单顺序可靠推断（保险做法：默认串行，或靠系统提示词让模型把有依赖的调用分开轮次点）。

### C. 上下文管理层

**7. LLM 无状态，"多轮记忆"的本质是什么？**

答：每次请求把历史全量重放进 messages 数组，服务端不保存任何对话状态；所谓"记忆"= 每次重新发一遍。本项目 `Turn.snapshot()` 每跳整体重发。推论：历史越长越贵越慢，所以需要截断/压缩策略。

**8. 按条数截断 vs 按 token 截断的取舍？为什么截断不能从中间随便截？**

答：条数截断实现简单但粗糙（一条 10 字和一条 2000 字 token 差百倍）；token 截断精确但要引入 tokenizer（且各厂商分词不同），成本高。不能随便截的三条约束：① system 必须始终在头部（位置语义）；② assistant(tool_calls) 与其 role=tool 结果必须成对保留，截散任何一个上游 400；③ 最好按完整轮次边界截。本项目 `HISTORY_MAX_MESSAGES=20` 滑动窗口，库里只存 user/assistant 纯文本，天然不会截散配对。

**9. system prompt 为什么每轮现拼而不是存历史？**

答：三个理由：① 改人设/换 agent 下一轮立即生效（实时组装，历史不残留旧版）；② 不占历史窗口额度（20 条额度全是有效对话）；③ 审计可追溯——落库时把当时生效的 systemPrompt 快照进 params_json，回答"这条回复当时用的哪版人设"。代码：`findBinding` 每轮实时读库 + `saveAssistantTurn` 快照。

### D. 架构层

**10. 工具注册表为什么每请求取而不是启动时缓存一次？**

答：工具可随时启停/增删（管理接口改完，下一次请求立即生效），启动缓存则每次改工具要重启服务。来源隔离（Spring Bean / 自定义 HTTP / 未来 MCP）都收在 `RegistryToolRegistry` 实现里，领域层只见 `Tool` 接口。代价是每请求多一次查表，可忽略。

**11. OpenAI 风格（role=tool）与 Anthropic 风格（tool_use/tool_result blocks）的差异放哪层适配？**

答：adapter/llm 层。`OpenAiCompatChatClient` 负责 HTTP JSON ↔ 领域模型（ChatRequest/ChatResponse/ChatMessage/ToolCall）互转；领域层只见统一模型。将来加 Anthropic 通道 = 新增一个 adapter 实现 `ChatClient` Port，领域和应用层零改动。Jackson 也只许出现在 adapter 层（项目架构约定），不渗入领域。

**12. 多智能体时，子 agent 的工具轮上下文要不要污染主会话历史？**

答：不要。子 agent 有自己独立的 Turn/上下文/工具轮，跑完只把最终结论（必要时加摘要）交回主会话。原因：① 主上下文不被工具中间态撑爆；② 跨 agent 语义混淆（子 agent 的 geocode 结果对主 agent 无意义）；③ 权限与审计边界清晰。主会话只保留两样：给子 agent 的任务描述 + 子 agent 返回的结论。

## 四、自判标准

遇到"模型不调工具 / 调错参数 / 死循环 / 忘了前文"，按固定顺序查三处：

1. messages 数组实际发了什么（看 `trace_json`）
2. tools 说明书怎么描述的（description 与 JSON Schema）
3. 循环终止条件是什么

80% 的 agent bug 落在这三处。
