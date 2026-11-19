# Agent 循环对标调研：pi 与 deepseek-harness（dsh）

> 调研日期：2026-11-17 · 调研人：旺仔 + 用户 · 用途：study-pi 学习项目下一步演进参考
> 源码版本：本地 workspace2 工作副本（`D:/workspace2/pi/`、`D:/workspace2/deepseek-harness/`）

## 0. 为什么做这次调研

我们在 study-pi（02-java-agent）里实现了最小 agent 循环（`ChatAppService.while(true)` + `LoopPolicy` 5 跳预算），
并通过佳木斯 4 跳自纠演示验证了多轮循环与失败自纠。本次对标两个工业级开源 harness 的循环实现，
找差距、定下一步演进方向。

## 1. 三家循环结构对比

| 维度 | study-pi（我们） | pi | dsh |
|---|---|---|---|
| 语言/形态 | Java / Spring Boot 同步服务 | TypeScript / 事件流 | TypeScript / 事件溯源 |
| 循环结构 | 单层 `while(true)`（ChatAppService:195） | 双层：外层 follow-up + 内层工具轮（agent-loop.ts runLoop） | `kick: while(await this.turn())` + `turn: while(true){step}`（agent.ts:253/315） |
| 循环继续条件 | 模型点单（ToolCallRequest） | 点单 或 有排队消息 | inbox 有待处理消息 |
| 跳数上限 | 硬 5 跳（LoopPolicy.maxToolRounds） | 无硬上限 | 无硬上限 |
| 截止方式 | 说话即 break / 5 跳截断回填 | stopReason 判定 + shouldStopAfterTurn 钩子 + terminate 信号 | turnEnds 结构化原因 + inbox 空判定 |
| 流式 | ❌ 同步阻塞，整轮完成后返回 | ✅ 全程事件流逐 delta | ✅ session.append 事件溯源 |
| 用户中途插话 | ❌ 不支持 | ✅ steering / follow-up 两条队列 | ✅ inbox / claim / wakeDriver |
| 工具执行 | 串行 for | 默认并行（Promise.all），结果按原始点单顺序回填 | 串行 + ToolCallRecovery 崩溃补录 |
| 事件与 UI 关系 | timeline 事后拼装，前端读树 | emit(AgentEvent)，UI 是订阅者 | session.append 事件溯源 |

## 2. pi 循环详解（agent-loop.ts）

### 2.1 双层循环与两条队列

```
外层 while(true)                    ← follow-up 队列：agent 本来要停时，
  内层 while(hasMoreToolCalls          有排队消息就续新一轮
            || pendingMessages.length>0) ← steering 队列：每跳结束轮询，
  { 插话注入 → 流式助手响应 → 点单?       用户可中途插话打断
    执行工具 → turn_end 钩子 → 轮询 steering }
```

- **steering**：用户在 agent 跑的时候打字，消息不会丢——下一跳 assistant 响应前注入 context。
- **follow-up**：agent 自然收敛要退出时，检查 follow-up 队列，有消息就开新一轮外层迭代。
- 我们完全没有这两条队列（一次 HTTP 请求期间用户无法插话）。

### 2.2 事件流（SSE 的地基）

循环所有动作 emit 事件：`agent_start / turn_start / message_start / message_update（partial delta）/
message_end / tool_execution_start / tool_execution_update（长任务进度）/ tool_execution_end / turn_end / agent_end`。
`agentLoop()` 返回 `EventStream<AgentEvent>`——消费方（TUI/Web）只是订阅者。
我们前端靠「轮询树 + 事后 timeline」，上 SSE 必须先做这一步架构改造。

### 2.3 截断防护（stopReason=length）

> pi 源码注释：流式工具点单的参数是逐块拼接的，`length` 截断意味着参数可能**静默不完整**
> （JSON 能解析、schema 能校验，但内容缺了）。全部判死不执行，报错让模型重发。

```
stopReason === "length" → failToolCallsFromTruncatedMessage()：每个点单回填
  "Tool call was not executed: the response hit the output token limit..."
```

**我们的对应问题**：佳木斯演示中出现过 `finish_reason: too_long`（GLM max_tokens 截断），
当前 `ChatAppService` 对这种响应照常执行点单——unsafe，应抄此防护。

### 2.4 工具执行：并行但保序

- 默认 `executeToolCallsParallel`：prepare（参数校验+beforeToolCall 钩子）串行，执行并发，
  `toolResult` 消息**按原始点单顺序**发射（完成顺序可能乱）——transcript 顺序永远合法。
- 任何工具标 `executionMode: "sequential"` → 整批串行（混合并行/串行不支持，明确拒绝）。
- `terminate` 信号：工具结果可带 terminate；**批内全部 terminate 才停**（一票通过制反过来）。

### 2.5 钩子体系（下一步功能的挂点地图）

| 钩子 | 时机 | 对应我们想做的功能 |
|---|---|---|
| `beforeToolCall` | 参数校验后、执行前，可 block+reason | **危险工具审批门**（人工 in the loop） |
| `afterToolCall` | 执行后，可改写 result/isError/terminate | 结果脱敏、审计 |
| `transformContext` | 每跳 LLM 调用前变换消息列表 | **长会话压缩**（20 条硬截断的升级） |
| `prepareNextTurn` | turn 结束，可换 model/thinkingLevel | 中途换模型 |
| `shouldStopAfterTurn` | turn 结束，可强制停止 | 外部终止策略 |
| `getSteeringMessages` / `getFollowUpMessages` | 循环内轮询 | **用户插话** |

### 2.6 无硬跳数上限

pi/dsh 都不设 `maxToolRounds`。终止靠：模型自然收敛（不再点单）/ terminate 信号 /
shouldStopAfterTurn / AbortSignal（用户中断）。学习期我们保留 5 跳预算其实更安全，
但可做成 LoopPolicy 可配置 + 超限时让模型知道（我们已做回填提示，方向一致）。

## 3. dsh 循环详解（core/agent-loop/agent.ts）

### 3.1 三级结构：kick → turn → step

- `kick()`：`while (await this.turn()) {}`——turn 返回 true 表示 inbox 还有 pending，继续下一 turn。
- `turn()`：`while(true)` 内逐 step 推进；每个 turn/step 都有 append('turn/start'|'step/start') 边界事件。
- `turnEnds` 结构化原因：`completed / blocked / aborted / error / max-tokens`——turn 结束原因永远是结构化数据不是字符串。

### 3.2 max-tokens sticky

> 一旦某 step 撞 token 上限，后续正常完成的 step **不能把 turn 结局降级**——
> 防止"最后一步成功了就掩盖中途截断"的统计美化。

### 3.3 ToolCallRecovery（崩溃补录）

step 中途抛错时，`finally` 前把该步 pending 的工具结果补录进 session
（`tool/result` 事件带 sourceEventSeqs 溯源）——协议完整性：点单必须有结果，
即使进程级失败。与我们的「点单入树后即使达预算也回填结果」同思想，dsh 做到了崩溃级。

### 3.4 inbox / claim / wakeDriver

消息队列驱动：`this.inbox.claim(target, turn)` 认领消息；空闲时 `wakeDriver()` 唤醒；
`phase.abort = new AbortController()` 使旧 latch 失效（旧取消令牌过期机制）。

### 3.5 钩子链

`dispatch.waterfall('agent/pre-step', ...)` / `dispatch.serial('agent/turn-stopping', ...)`
——插件可以在固定管线点位介入（前置决策/收尾拦截），思想同 pi 钩子但以事件总线实现。

## 4. 差距总结与演进建议

**本质差异一句话**：我们是**同步函数**（调用方阻塞等完整结果），pi/dsh 是**事件驱动的状态机**
（队列+事件+钩子，人可随时插话、中断、唤醒）。

演进顺序建议（结合此前功能路线讨论）：

| 步骤 | 内容 | 解锁 |
|---|---|---|
| 1 | **截断防护**：finishReason=length/too_long 时判死本跳全部点单 | 修一个真实的 unsafe（成本半天） |
| 2 | **循环事件化**：循环内 emit 事件（点单/工具开始结束/正文 delta），timeline 改为订阅产物 | SSE 流式、实时工具状态、前端重构的地基 |
| 3 | **steering 队列**（插话） | 交互质变 |
| 4 | **beforeToolCall 审批门** | 危险工具人工确认 |
| 5 | **transformContext 压缩** | 长会话（替代 20 条硬截断） |
| 6 | agent-as-tool 子任务 | 多智能体 |

## 5. 关键源码路径（复盘入口）

- pi 循环主体：`D:/workspace2/pi/packages/agent/src/agent-loop.ts`（runLoop / streamAssistantResponse / executeToolCallsParallel / failToolCallsFromTruncatedMessage）
- pi 类型：`D:/workspace2/pi/packages/agent/src/types.ts`（AgentLoopConfig 全部钩子签名）
- dsh 循环主体：`D:/workspace2/deepseek-harness/packages/core/agent-loop/src/agent.ts`（kick/turn/step/preStep）
- dsh 工具：`D:/workspace2/deepseek-harness/packages/core/agent-loop/src/tool-calls.ts`（ToolCallRecovery）
- 我们对照：`src/main/java/com/study/agent/chat/application/ChatAppService.java`（195 行起 while 循环）
- 我们策略：`src/main/java/com/study/agent/chat/domain/model/valueobj/LoopPolicy.java`

## 6. 知识库镜像

本报告已沉淀至 Obsidian：`20_Knowledge/知识/pi与deepseek-harness的Agent循环架构调研.md`（精简版）。
