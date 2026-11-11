# pi 工具系统调研笔记（必答五问）

> 调研对象：本机 npm 包 `@earendil-works/pi-coding-agent` v1.5.0
> 路径：`C:/Users/wly32/AppData/Roaming/npm/node_modules/@earendil-works/pi-coding-agent`
> 包结构：`docs/`（文档）+ `dist/`（编译产物，含 .d.ts 类型定义与 .js 实现可读）。
> 核心依赖三个包：`@earendil-works/pi-agent-core`（agent loop）、`@earendil-works/pi-ai`（LLM 流式/类型）、本包（内置工具/扩展/会话）。
> 调研方法：读 `dist/**/*.d.ts` 类型定义 + `dist/**/*.js` 实现 + `docs/*.md`，关键结论均注明文件出处。行号以本机 v1.5.0 为准，可能与 GitHub 主干有偏移。

---

## 一、工具如何定义（接口 / JSON Schema / 参数校验）

### 1.1 三层类型：声明 → 执行 → 应用

pi 把"工具"拆成三层接口，职责分离很干净：

| 层 | 包/文件 | 接口 | 职责 |
|---|---|---|---|
| 声明层 | pi-ai `dist/types.d.ts` L538-545 | `Tool<TParameters>` | 只给 LLM 看：`{ name, description, parameters(JSON Schema), constrainedSampling? }` |
| 执行层 | pi-agent-core `dist/types.d.ts` | `AgentTool extends Tool` | 运行时执行：`label`、`prepareArguments`、`outputSchema`、`execute(...)`、`replay`、`executionMode` |
| 应用层 | 本包 `dist/core/extensions/types.d.ts` L470-540 | `ToolDefinition` | 扩展 API 全集：渲染（`renderCall`/`renderResult`/`renderShell`）、系统提示元数据（`promptSnippet`/`promptGuidelines`）、暴露控制（`exposure`/`namespace`/`annotations`/`reachesTools`/`defaultActive`/`prepareLoadout`） |

- `AgentTool.execute` 签名（pi-agent-core `dist/types.d.ts`）：
  `(toolCallId, params, signal?: AbortSignal, onUpdate?: AgentToolUpdateCallback) => Promise<AgentToolResult>`
  ——工具天生支持**取消信号**和**流式进度回调**（onUpdate 产生 `tool_execution_update` 事件）。
- 应用层 `ToolDefinition` 经 `wrapToolDefinition()` 包装成核心 runtime 用的 `AgentTool`（本包 `dist/core/tools/tool-definition-wrapper.d.ts`）；反向也有 `createToolDefinitionFromAgentTool()`，保证注册表始终"定义优先"。
- `parameters` 接受**任意 JSON Schema**：pi-schema builder、TypeBox、裸 JSON Schema 对象均可（pi-ai `types.d.ts` L537 注释）；TypeScript 侧通过 `Static<TParameters>` 从 schema 推导 `execute` 的参数类型（pi-agent-core `types.d.ts` `AgentToolParams`），即"schema 即类型"。

### 1.2 结果也是双层设计

`AgentToolResult`（pi-agent-core `types.d.ts`）：

```ts
{
  content: (TextContent | ImageContent)[];  // 给模型看（进上下文）
  details: T;                               // 给 UI/日志（不进上下文）
  structuredContent?: JsonValue;            // 给程序化调用方，注释明确 "Not sent to the model"
  isError?: boolean;                        // 不抛错也能报告失败，details/structuredContent 仍保留
  terminate?: boolean;                      // 整批工具结果都为 true 时触发批内早停
  usage?: Usage;                            // 工具自身消耗（不计入主上下文用量）
}
```

`outputSchema` 声明 `structuredContent` 的 JSON Schema，codemode 脚本拿到的是结构化结果而非文本（本包 `extensions/types.d.ts` outputSchema 注释）。

### 1.3 参数校验：统一前置、宽容 coerce、错误回喂

出处：pi-ai `dist/utils/validation.js`（全文已读）。

- **按 schema 对象缓存编译后的 validator**（`WeakMap`，schema 与工具同生命周期，零重复编译开销）。
- `compile(schema, { coerce: true })`：宽容模型的常见脏参数——`"42"`→42、单值→数组、`null`→可选字段缺省。
- 校验前 `structuredClone(toolCall.arguments)`：工具改参数不会污染 transcript 里的原始调用记录。
- 失败时抛出格式化错误：点分路径（`/edits/0/oldText` → `edits.0.oldText`）+ 逐条错误 + **原样回贴收到的参数 JSON**——错误信息是给模型看的，方便它自纠。
- 透传 `toolCall.argumentsError`：流式参数 JSON 救不回来时（见下文截断处理），直接拒绝校验。
- 校验发生在 agent loop 的 `prepareToolCall` 里（pi-agent-core `agent-loop.js`），工具 `execute` 内部零校验代码。

---

## 二、工具如何注册（内置清单 / 扩展注册 / 启停）

### 2.1 内置工具：全工厂、无单例

出处：本包 `dist/core/tools/index.js` + `index.d.ts`。

- 内置共 **8 个**：`read / bash / powershell / edit / write / grep / find / ls`（`allToolNames` Set）。
- 每个都是 `createXxxToolDefinition(cwd, options)` 工厂，**不存在全局单例**；`ToolsOptions` 允许按工具注入配置与依赖（如 `BashOperations`、`EditOperations` 接口，方便测试替身/远端执行）。
- 组合出口：`createAllTools` / `createCodingTools` / `createReadOnlyTools`（按需挑子集，如 plan-mode 只装只读集）。

### 2.2 扩展注册：运行时即时生效

出处：`docs/extensions.md` L1580-1584、L204。

- `pi.registerTool(ToolDefinition)`——扩展加载时、`session_start`、命令处理器、任意事件处理器里都可调用；**新工具即时出现在 `pi.getAllTools()`，无需 `/reload`**。
- 注册即激活，除非：`defaultActive: false`，或 `exposure` 不是 `direct`/`model-only`。
- 覆盖内置工具：同名注册自动继承内置渲染器；`createReadToolDefinition()` 等工厂可复制内置的 promptSnippet/promptGuidelines（docs/extensions.md L2401）。
- MCP 服务器的工具走同一通道进来（`@earendil-works/pi-mcp` 包，`namespace` 按 MCP 服务器分组，docs/mcp.md）。

### 2.3 启停与暴露（伸缩性的关键）

出处：`docs/extensions.md` L1892-1922（API）、L2738-2750（Tool Exposure）、L2633-2641（loader 模式）。

- **启停 API**：`pi.setActiveTools(names)` / `getActiveTools()` / `getAllTools()`；未知与 `hidden` 名字被忽略；`--tools` CLI 参数和 `defaultTools` 设置也能激活 `defaultActive:false` 的工具。
- **五种 exposure**：
  | exposure | 含义 |
  |---|---|
  | `direct` | 模型直接调用（默认） |
  | `model-only` | 声明给模型但不可直接执行 |
  | `deferred` | 不占声明位，由内置 `tool_search` 工具检索后加载 |
  | `codemode` | 只能从 codemode 脚本调用（不 active 也可调） |
  | `hidden` | 完全对模型隐藏 |
- 这一套支撑"从 8 个工具全量声明"到"成百上千工具按需检索"的伸缩：大量工具注册时 `defaultActive:false` + `exposure:"deferred"`，只有搜索命中才进声明（docs/extensions.md L2637 "loader 模式"三步法）。
- `prepareLoadout` 钩子还能在激活时改写声明（如把可编排工具列表写进自己的 description）。

---

## 三、agent loop：点单 → 执行 → toolResult 回填（含流式 delta 组装）

出处：pi-agent-core `dist/agent-loop.js`（680 行，全文已读）+ `types.d.ts`。这是全包最核心的文件。

### 3.1 主循环结构（runLoop，双层 while）

```
外层 while(true)                     ← follow-up 消息驱动（agent 本该停了又有排队消息）
  内层 while(hasMoreToolCalls || 有排队消息)   ← 工具调用 + steering 驱动
    1. declareToolChanges()           ← 工具集 diff，系统消息补丁（见第四节）
    2. prepareRequest 钩子            ← 可临时换 model/context/thinkingLevel
    3. streamAssistantResponse()      ← 流式拿 assistant 消息
    4. stopReason 分流：
       - error/aborted → 硬退出（turn_end + agent_end）
       - length       → failToolCallsFromTruncatedMessage()：整批工具调用作废
       - 有 toolCall  → executeToolCalls() → toolResult 消息回填 → 继续内层
    5. finishTurn 钩子（可强制 end/continue）
    6. getSteeringMessages()          ← 用户插话注入下一轮
  外层：getFollowUpMessages() → 有则继续，无则退出 agent_end
```

### 3.2 流式 delta 组装：provider 层组装，loop 只做引用替换

- **事件协议**（pi-ai `dist/types.d.ts` L585-643 `AssistantMessageEvent`）：`start → text_start/text_delta/text_end → thinking_* → toolcall_start/toolcall_delta/toolcall_end → done|error`。每个事件都带 `partial`。
- **关键设计**：`partial` 是**共享的 live 对象**（"the shared live response-so-far helper, not an event-time snapshot"，pi-ai types.d.ts L579 注释）。组装发生在 **provider 适配层**——例如 `pi-ai/dist/api/anthropic-messages.js` 把 Anthropic 的 `content_block_delta` 直接推到共享 `output.content` 数组上（push 新块 / 原地改文本），每个事件携带同一对象的引用。
- **loop 侧零拼接逻辑**（agent-loop.js `streamAssistantResponse`）：`partialMessage = event.partial`，整体替换 `context.messages` 尾元素，然后 `emit({type:"message_update", message:{...partialMessage}})`（浅拷贝发给 UI，避免 UI 直接改共享对象）。`done` 事件时用 `await response.result()` 拿最终消息替换。
- 结论：**组装职责下沉到 provider 层，loop 与"如何解析某家 API 的流"完全解耦**；换 provider 只换 streamFn。

### 3.3 "length" 特判：截断消息的工具调用全部作废

agent-loop.js `failToolCallsFromTruncatedMessage`：输出被 token 上限截断时，流式工具参数是靠"best-effort JSON 打捞"拼出来的，**参数可能 parse 通过但静默不完整**——所以整批工具调用不执行，逐个发 error toolResult："……hit the output token limit……Re-issue the tool call with complete arguments."，让模型重发。这是对"半截参数比报错更危险"的防御。

### 3.4 执行批次：并行准备 + 顺序声明

agent-loop.js `executeToolCalls`：

- 任一工具声明 `executionMode:"sequential"` 或配置选 sequential → 全串行；否则走并行：
  - **prepare 阶段串行**（找工具 → prepareArguments shim → validateToolArguments → beforeToolCall 钩子），
  - **execute 阶段 `Promise.all` 并发**，`tool_execution_end` 按完成顺序发，
  - **toolResult 消息按 assistant 源顺序回填**（transcript 确定性，重放/审计/缓存都稳定）。
- `beforeToolCall` 返回 `{block:true}` → 不执行，发 error toolResult（权限门就是这么实现的）；`afterToolCall` 可逐字段覆盖结果（content/details/isError/usage/terminate，无深合并；换 content 而不带 structuredContent 时后者被丢弃，防止不一致）。
- 工具抛错 → `createErrorToolResult()`，**循环永不因工具异常中断**；abort 检查穿插在每个阶段。
- `runToolCall()` 是导出的单调用通道：工具内部调别的工具时走同一 prepare→execute→finalize 管线，权限钩子照常生效。

### 3.5 toolResult 回填

agent-loop.js `createToolResultMessage`：

```ts
{ role:"toolResult", toolCallId, toolName,
  content: result.content ?? [],   // 规范化防 null（JS 扩展可能不返回 content）
  details, usage, isError, durationMs, timestamp }
```

append 进 `context.messages` 与 `newMessages`，emit `message_start`/`message_end`。**toolResult 与 user/assistant 同级，是消息不是附件**——下一轮 LLM 请求天然可见，模型据此决定继续调工具还是收工。

### 3.6 完整事件协议

`AgentEvent`（pi-agent-core types.d.ts）：`agent_start / turn_start / message_start / message_update / message_end / tool_execution_start / tool_execution_update / tool_execution_end / turn_end / agent_end`。UI/扩展全程只消费事件，不碰内部状态。

---

## 四、工具与上下文管理的关系

### 4.1 存储 ≠ 上下文：JSONL 会话树 + 投影

出处：`docs/session-format.md`。

- 会话 = JSONL 文件，条目带 `id`/`parentId` 构成**树**（v3 格式），leaf 指针决定活跃分支；`/fork`、`/tree` 切支，离开的分支可存 `branch_summary` 条目。
- 每条 `message` 条目存 `AgentMessage` 全量（含 toolResult 的 details）——**存储是"发生的既成事实"**；发给模型的上下文是每次请求**现算的投影**：`transformContext`（AgentMessage 级裁剪/注入）→ `convertToLlm`（AgentMessage[] → LLM Message[]）→ `normalizeContext`（pi-ai：把 systemPrompt/tools 折进首条系统消息，产出带类型品牌的 `TranscriptContext`，裸 Context 想漏进 provider 都编译不过，pi-ai types.d.ts L556-570）。

### 4.2 toolResult：入会话日志，默认全量进 LLM 上下文，截断责任在工具侧

- 回填即持久化：toolResult 消息原样写进会话 JSONL（session-format.md 示例条目）。
- `convertToLlm`（本包 `dist/core/messages.js` L75-115）对 `system/user/assistant/toolResult` 四种角色**原样透传**——即工具结果默认全量进上下文。
- **超大结果的处理前置在工具内部**（`dist/core/tools/truncate.js`）：双阈值 **2000 行 / 50KB**，先到先停，不产生半行；`read` 用 head 截断（保留开头），`bash` 用 tail 截断（保留结尾）；截断后附 `totalLines/totalBytes/truncatedBy` 元数据。bash 的中间态消息（bashExecutionMessage）截断时在文本里注明 `[Output truncated. Full output: <path>]`（messages.js `bashExecutionToText`）——**模型看不见全量，但知道去哪拿**。
- 结论：pi 没有在 loop 层做"结果过大自动截断"，而是把截断做进每个工具的输出约定里；loop 层防的是参数截断（3.3 节）。

### 4.3 哪些东西不进 LLM 上下文

| 进上下文 | 不进上下文 |
|---|---|
| toolResult.content（截断后的文本） | `structuredContent`（"Not sent to the model"） |
| toolResult 的 isError（作为消息属性） | `details`（UI 专用） |
| CustomMessageEntry（扩展注入，display 控制 UI 可见性） | CustomEntry（扩展状态持久化，session-format.md 明确 "Does NOT participate in LLM context"） |
| compactionSummary / branchSummary（转成 user 消息文本） | UsageEntry（usage 记账条目，"does not participate in LLM context"） |

### 4.4 工具声明 = 系统消息补丁，全程留痕（pi 最独特的设计）

出处：agent-loop.js `declareToolChanges`（L~245-290 及函数注释）+ session-format.md "SessionMessageEntry" 一节 + `docs/extensions.md` L2633、L657。

- **transcript 的系统消息承载 prompt 和工具声明**：会话首条系统消息带全部 prompt sections（含 `tools` section）+ 工具声明全集；之后的工具增删**不维护任何独立状态条目**，而是以系统消息补丁（`toolsAdded`/`toolsRemoved` 字段）写进 transcript。
- `declareToolChanges` 在每次请求前运行：diff「transcript 已声明的工具集」vs「`context.tools` 可执行集」，差量写进 pending 系统消息（已有一条就合并字段，没有就新插一条）——**回放 transcript 按序重放即得当前 prompt+工具集，天然可审计、可恢复、可分支**。
- 系统提示本身也是结构化 sections + 补丁：`buildSystemPromptSections` / diff（本包 `dist/core/system-prompt.d.ts` L52-73），扩展改 sections 时只补丁变化的 section；支持中段系统消息的模型（如 Anthropic）可原位打补丁**保留缓存前缀**，不支持的模型整体重放（docs/extensions.md L657）。
- 压缩边界也带工具 checkpoint：`CompactionEntry` 存 summary + `firstKeptEntryId` + 压缩时刻的完整系统消息（含工具声明），恢复时成为压缩后上下文的首条系统消息（session-format.md）。
- `ContextEditEntry`：append-only 修正历史条目（`replacement:null` 即从模型上下文剔除），原始历史永不改（session-format.md）。

### 4.5 合同式健壮性

loop 的多个钩子带显式合同注释：`StreamFn`/`convertToLlm`/`transformContext`/`getApiKey` 均 "must not throw or reject"（pi-agent-core types.d.ts），失败要编码进事件流（stopReason error/aborted + errorMessage）而不是中断 loop——**append-only 会话日志因此永不因半途异常而残缺**。

---

## 五、对 02-java-agent（Java 手写框架）的借鉴点

对照现状：`ToolDefinition`/`ToolCall`/`ToolExecution` 领域模型已就绪，`RegistryToolRegistry` 管注册，`AnthropicChatClient`/`OpenAiCompatChatClient` 双通道，正在按 pi 会话树改造上下文（见 docs/context-design-notes.md）。以下 5 条按性价比排序：

### 5.1 声明与执行拆两层，声明可序列化（对齐现有改造）

pi 的 `Tool`（纯声明）→ `AgentTool`（+执行）→ `ToolDefinition`（+UI/元数据）三层，核心 loop 只认识前两层。建议 Java 侧把 `ToolDefinition` 拆成 `ToolDeclaration` record（name/description/JSON Schema，可 Jackson 序列化）+ `ToolExecutor` 接口，`RegistryToolRegistry` 分开管理。这样工具声明才能像 pi 一样**直接写进 chat_message 的系统消息条目**（context-design-notes.md 的 entry_type=system 计划正好需要）。

### 5.2 参数校验统一前置：coerce + 错误回喂模型

照 pi `validateToolArguments` 模式：loop 内统一校验（Java 可用 networknt/json-schema-validator），开启 coerce 宽容 LLM 脏参数（`"42"`→数字、单值→数组）；校验失败**不抛异常断流**，转成 `isError=true` 的 toolResult 回喂模型让它自纠，错误文案带上「逐字段路径 + 原样参数 JSON」。工具实现类里从此零校验样板代码。校验器按 schema 缓存（pi 用 WeakMap，Java 用 ConcurrentHashMap 即可）。

### 5.3 toolResult 双通道 + 截断前置

现在 `ToolExecution` 结果单一通道。借鉴 pi：**content 给模型（截断后）、details 给前端（全量）**分离；截断统一走一个 `Truncation` 工具类（双阈值：行数+字节数，先到先停），bash 类工具截断时附「完整输出落盘路径」，模型需要时可再 read。超长输出（如 grep 大结果）永远不该原样进 LLM 上下文——这是 token 成本与上下文污染的第一道闸。

### 5.4 工具集变更做成系统消息补丁（留痕即状态）

pi 不存"当前工具集"状态，`toolsAdded/toolsRemoved` 作为系统消息进 transcript，回放即状态。Java 版将来若支持动态工具（MCP 接入、按需启停），照此模式：每次变更 append 一条 `entry_type=system` 的补丁条目，投影函数重放即得当前声明——恢复会话、审计、多分支回滚全都免费获得。**不要引入独立内存状态**，那会破坏 append-only 原则（context-design-notes.md 第 0 节正是这个原则）。

### 5.5 loop 错误兜底哲学：永不向上抛

pi 三处防御值得照抄：
1. **stream/转换函数合同"must not throw"**：`AnthropicChatClient` 的 SSE 解析任何失败都编码成「stopReason=error 的 assistant 消息 + errorMessage 字段」进会话树，而不是让异常打断 append-only 链；
2. **length 特判**：响应被 max_tokens 截断时，本批工具调用全部作废并明说"参数可能被截断，请重发"（半截参数执行比报错危险得多）；
3. **工具抛错→error toolResult 继续循环**：单工具失败永远是"模型可见的一次反馈"，不是"系统故障"。

---

## 附：关键文件索引

| 主题 | 文件 |
|---|---|
| 工具/loop 类型定义 | `node_modules/@earendil-works/pi-agent-core/dist/types.d.ts` |
| agent loop 实现 | `node_modules/@earendil-works/pi-agent-core/dist/agent-loop.js` |
| LLM 消息/流式事件类型 | `node_modules/@earendil-works/pi-ai/dist/types.d.ts` |
| 参数校验 | `node_modules/@earendil-works/pi-ai/dist/utils/validation.js` |
| provider 流式组装示例 | `node_modules/@earendil-works/pi-ai/dist/api/anthropic-messages.js` |
| 内置工具清单与工厂 | `dist/core/tools/index.js` + `index.d.ts` |
| 截断工具 | `dist/core/tools/truncate.js` |
| ToolDefinition 扩展接口 | `dist/core/extensions/types.d.ts` |
| ToolDefinition→AgentTool 包装 | `dist/core/tools/tool-definition-wrapper.d.ts` |
| 会话格式（树/补丁/压缩） | `docs/session-format.md` |
| 扩展注册/启停/exposure | `docs/extensions.md` |
| convertToLlm（上下文投影） | `dist/core/messages.js` |
| 系统提示 sections/diff | `dist/core/system-prompt.d.ts` |

> 调研人：卡卡西（worker-zhou）· 2026-02-06 · 供 02-java-agent 工具系统与上下文改造参考
