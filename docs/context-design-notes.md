# 上下文管理改造设计笔记：从线性表到 pi 式会话树

> 目标：照搬 pi 的会话模型（append-only 事件日志 + id/parentId 树 + 投影函数），
> 为多轮多次调用、fork、回滚、上下文压缩提前打好地基。
> 参考：pi `docs/session-format.md`（本机 npm 包内）。

## 0. 核心原则（pi 的三条，全部继承）

1. **只追加、永不修改**：连"改历史"都是新条目（context_edit），审计链完整。
2. **存储 ≠ 上下文**：库里存的是"发生的既成事实"（树），发给模型的是"每次现算的投影"（视图）。
3. **线性链是树的退化形态**：迁移期间 parent=前一条即为线性，行为与现在完全一致——所以可以分步走，每步都可运行。

## 1. 现状盘点（改什么、为什么能动）

| 现状 | 位置 | 问题 |
|------|------|------|
| `chat_message` 线性表，靠 BIGSERIAL 排序 | PostgresChatSessionRepository | 无法分叉/回滚；工具中间态根本不入库，刷新后回放不完整 |
| `role` 列混用两层概念 | 同上 | user/assistant 是 LLM 角色，event 是存储层类型——pi 分为 entry_type + role 两层 |
| `findRecentMessages` 线性窗口 | Port + loadHistory | 树化后取的是"路径"不是"最近 N 行" |
| 三个 append 方法各自 INSERT | 同上 | 无 parent 挂接点，无 leaf 维护 |
| `TimelineEntry` 平铺无 id | domain | 单轮内因果靠顺序猜，前端只能流水账展示 |
| `chat_session` 无 leaf 指针 | 同上 | 树需要"当前位置"才能投影出活跃分支 |

领域模型的好消息：`ChatMessage` 已支持 `assistantToolCalls`/`toolResult`，`Turn` 已是 append-only 日志——**领域层基本就绪，要动的主要是持久化边界**。

## 2. 表结构改动（幂等，沿用现有 ADD COLUMN IF NOT EXISTS 模式）

```sql
-- chat_message：树化三件套
ALTER TABLE chat_message ADD COLUMN IF NOT EXISTS entry_id   VARCHAR(12);
ALTER TABLE chat_message ADD COLUMN IF NOT EXISTS parent_id  VARCHAR(12);
-- 存储层类型：message(对话消息) | event(操作留痕) | compaction(压缩·未来) | context_edit(修正·未来)
-- role 列保留，含义收窄为 message 条目内的 LLM 角色（user/assistant/tool）
ALTER TABLE chat_message ADD COLUMN IF NOT EXISTS entry_type VARCHAR(16) NOT NULL DEFAULT 'message';
CREATE UNIQUE INDEX IF NOT EXISTS uk_msg_entry  ON chat_message (entry_id);
CREATE INDEX IF NOT EXISTS idx_msg_parent ON chat_message (session_id, parent_id);

-- chat_session：当前位置指针（树的 leaf）
ALTER TABLE chat_session ADD COLUMN IF NOT EXISTS leaf_entry_id VARCHAR(12);
```

**旧数据一次性回填**（parent = 同会话按序前一行，旧对话退化为线性链，行为不变）：

```sql
WITH ordered AS (
  SELECT id, LAG(id) OVER (PARTITION BY session_id ORDER BY id) AS prev_id
  FROM chat_message
)
UPDATE chat_message m SET
  entry_id   = lower(lpad(to_hex(m.id), 8, '0')),
  parent_id  = (SELECT lower(lpad(to_hex(o.prev_id), 8, '0')) FROM ordered o WHERE o.id = m.id),
  entry_type = CASE WHEN m.role = 'event' THEN 'event' ELSE 'message' END
WHERE m.entry_id IS NULL;

UPDATE chat_session s SET leaf_entry_id =
  (SELECT entry_id FROM chat_message m WHERE m.session_id = s.id ORDER BY id DESC LIMIT 1);
```

## 3. 领域与 Port 改动

### 3.1 Port（ChatSessionRepository）

```java
// 新增三个低层方法（树机制的落点）：
String findLeaf(String sessionId);                    // 当前位置；会话无消息 → null
String appendEntry(SessionEntryDraft draft);          // 统一追加：内部 parent=draft.parentId，
                                                      // 写后 UPDATE chat_session.leaf_entry_id = 新 entry_id，返回 entryId
List<PathEntry> findPath(String sessionId);           // 投影第一步：从 leaf 沿 parent 回溯到根，正序返回
                                                      // WITH RECURSIVE（见 §4）

// 三个语义化方法保留（appendUserMessage / appendAssistantMessage / appendEvent），
// 内部改为走 appendEntry；签名各加一个 parentEntryId 参数（或重载）。

// HistoryMessage 升级：
record PathEntry(String entryId, String parentId, String entryType,
                 String role, String content, String paramsJson) {}
```

`SessionEntryDraft`：entryType + role + content + paramsJson + parentId（领域值对象，id 由仓储生成 8-hex）。

### 3.2 ChatAppService 写路径

```
askInSession:
  parent = findLeaf(sessionId)                       // 新会话 null
  userEntryId  = appendUserMessage(parent, …)        // leaf → user 行
  doAsk(...)                                          // 工具轮中间态【新】：
    stubEntryId  = appendEntry(message, assistant, 点单原文, parent=userEntryId)
    toolEntryIds = appendEntry(message, tool, 结果, parent=stubEntryId)  ×N
  assistantEntryId = appendAssistantMessage(parent=最后一个tool行, …)
  // leaf 已被 appendEntry 逐步推进，无需手动 update
switchAgent:
  appendEvent(parent=findLeaf, …)                    // event 上链，投影时跳过
```

**工具中间态入库是本次最大的行为变化**：assistant(tool_calls) 存根行 + 每条 tool 结果行全部落库
（params_json 带点单/结果原文）——pi 的 toolResult 条目等价物。这是 fork/回滚/完整回放的前提。

### 3.3 读路径（投影函数）

```sql
-- findPath：从 leaf 回溯到根
WITH RECURSIVE path AS (
  SELECT * FROM chat_message
   WHERE entry_id = (SELECT leaf_entry_id FROM chat_session WHERE id = ?)
  UNION ALL
  SELECT m.* FROM chat_message m JOIN path p ON m.entry_id = p.parent_id
)
SELECT * FROM path ORDER BY id;   -- 恢复时间正序
```

`loadHistory` 改名 `buildContext(sessionId)`，投影规则（现阶段的全部规则）：

1. 路径上 `entry_type = 'message'` 的条目才产生 LLM 消息（event/未来 compaction/context_edit 跳过）
2. 映射 role+content → ChatMessage：user/assistant 照旧，**新增 tool 行 → ChatMessage.toolResult**，
   assistant 行若 params_json 带 toolCalls → assistantToolCalls（存根回传协议从此由库里数据保证）
3. 滑动窗口仍保留（暂不压缩），但**按完整轮截断**：从尾部往前凑 20 条后，若切进某轮中间
   （tool/stub 行开头），向前回退到最近的 user 行——树结构下配对永不被截散

未来升级路径（本次不做，只留类型位）：
- compaction：插一条 `entry_type=compaction`（摘要 + firstKeptEntryId），投影遇它 → 摘要替换其祖先、保留边界后原文
- context_edit：投影时对每个 targetId 应用"最新一条修正"

## 4. TimelineEntry 同步树化（单轮内存时间线）

- record 加 `id` + `parentId`（nullable，旧前端数据无此字段 → 平铺渲染，向后兼容）
- ChatAppService 组 timeline 时维护 `lastLlmCallId`：llm_call 顶层（parent=user_in），tool_exec 挂当前 llm_call
- 前端 trace.js 按 parentId 分组缩进："顶层=跳的序列，每跳下挂工具块"

## 5. fork / 回滚（本次只留口，不实现）

| 能力 | 落地方式（未来一句话） |
|------|----------------------|
| 回滚/重新生成 | `UPDATE chat_session SET leaf_entry_id = 历史entry` —— 树上旧分支数据天然还在 |
| fork | `chat_session` 加 `parent_session_id` 列，新会话引用旧会话（pi 的 SessionHeader.parentSession） |
| 分支切换 UI | leaf 就是"当前位置"的全部秘密：切分支 = 改指针 |
| 压缩 | entry_type=compaction（§3.3） |

## 6. 落地顺序（四步，每步可编译可运行）

1. **DDL + 回填**（§2）：加列、回填 entry_id/parent/leaf——纯加法，行为零变化
2. **写路径接树**（§3.1/3.2 前半）：appendEntry + leaf 维护，三个语义方法改内部——行为零变化（链=退化树）
3. **读路径投影**（§3.3）：findPath 递归 CTE 替换 findRecentMessages + 按轮截断——行为零变化
4. **新能力**：工具中间态入库 + TimelineEntry 树化 + trace.js 缩进渲染——开始有可感知变化

风险点备忘：
- 递归 CTE 加 depth 上限防环（append-only 理论无环，防御式编程）
- entry_id 全局唯一即可（8-hex 碰撞概率对学习项目足够）
- 前端两处消费：trace.js（timeline 树）、消息列表（getSession 的 MessageRow 需补 entryId/parentId 字段）
