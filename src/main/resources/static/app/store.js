/**
 * 全局状态（reactive 单例）+ 业务动作。
 *
 * 架构取舍：Vue 的响应式本身就是状态容器，不需要再引 Pinia（学习项目保持零依赖）。
 * 组件只读 state、只调 actions —— 数据流单向，好排查。
 *
 * 关键约定（与旧版一致，别踩）：
 * - messages 是"当前会话的消息流"，聊天视图与调用链视图共用同一份数据（不再是两份 DOM + 两份数组）
 * - system 每轮现拼不入库，"当次实际发送的 system"唯一真值 = 该次调用 requestBody.messages[0]
 */
import { reactive, computed } from './vue.js';
import { api } from './api.js';
import { nowTime, shiftTime, extractCallSystem } from './utils.js';
import { message } from './naive.js';

const CFG_KEY = 'study-pi.params';
const UI_KEY = 'study-pi.ui';
const AGENT_KEY = 'study-pi.agentId';

const PARAM_IDS = ['model', 'temperature', 'top_p', 'max_tokens', 'n', 'presence_penalty', 'frequency_penalty', 'seed', 'stop'];
const NUMERIC = new Set(['temperature', 'top_p', 'max_tokens', 'n', 'presence_penalty', 'frequency_penalty', 'seed']);

export const state = reactive({
  // 会话
  sessions: [],
  archived: [],
  currentSessionId: null,
  currentAgentId: null,
  messages: [],
  sending: false,
  // 上下文投影（L3：模型实际看到的上下文路径）：{leafEntryId, entryIds}；旧数据/读取失败为 null → 前端不展示
  projection: null,

  // 视图（整页切换，参考 deepseek harness：侧栏保留，主区域整页换）
  // chat=对话 · trace=调用链 · agents/tools/settings=管理页
  view: 'chat',
  focusIdx: null, // 从气泡跳到调用链时定位的消息下标
  sidebarOpen: true,
  search: '',

  // 配置
  config: {},
  agents: [],
  tools: [],
  newAgentId: 'default', // 新会话默认 agent
  channels: [], // LLM 渠道清单（/api/channels，含默认标记）
  selectedChannelId: '', // composer 渠道下拉选择；空 = 默认渠道
  selectedModel: '', // composer 模型下拉选择；空 = 渠道默认模型

  // 瞬时提示（右下角 toast）
  toast: null,
});

export const PARAM_ID_LIST = PARAM_IDS;
export const NUMERIC_PARAMS = NUMERIC;

/** 已自定义的参数项（侧栏/底部芯片用）。 */
export const activeParams = computed(() =>
  PARAM_IDS.filter((n) => String(state.config[n] ?? '').trim()));

export const currentModelLabel = computed(() => String(state.config.model || '').trim() || '默认模型');

export const currentAgent = computed(() =>
  state.agents.find((a) => a.id === (state.currentAgentId || state.newAgentId)) || null);

export const enabledToolCount = computed(() => state.tools.filter((t) => t.enabled).length);

/** 会话搜索过滤（标题模糊匹配）。 */
export const filteredSessions = computed(() => {
  const q = state.search.trim().toLowerCase();
  if (!q) return state.sessions;
  return state.sessions.filter((s) => String(s.title || '').toLowerCase().includes(q));
});

// ---------- 配置 ----------
export function loadConfig() {
  try { state.config = JSON.parse(localStorage.getItem(CFG_KEY)) || {}; } catch { state.config = {}; }
}
export function saveConfig(patch) {
  state.config = { ...state.config, ...patch };
  localStorage.setItem(CFG_KEY, JSON.stringify(state.config));
}
export function resetConfig() {
  state.config = {};
  localStorage.setItem(CFG_KEY, JSON.stringify(state.config));
}
/** 生效配置 → 请求 payload（空值不发送，由上游取默认）。 */
export function collectParams() {
  const payload = {};
  PARAM_IDS.forEach((name) => {
    const raw = String(state.config[name] ?? '').trim();
    if (!raw) return;
    if (name === 'stop') {
      const stops = raw.split(',').map((s) => s.trim()).filter(Boolean);
      if (stops.length) payload.stop = stops;
      return;
    }
    if (NUMERIC.has(name)) {
      const num = Number(raw);
      if (!Number.isNaN(num)) payload[name] = num;
      return;
    }
    payload[name] = raw;
  });
  // 渠道/模型：composer 下拉的选择（每次请求级生效，非会话绑定）。
  // model 优先级：SettingsPanel 的显式覆盖 > composer 下拉 > 服务端渠道默认
  if (state.selectedChannelId) payload.channelId = state.selectedChannelId;
  if (!payload.model && state.selectedModel) payload.model = state.selectedModel;
  return payload;
}

// ---------- UI 状态 ----------
export function loadUi() {
  try {
    const ui = JSON.parse(localStorage.getItem(UI_KEY)) || {};
    if (ui.sidebarOpen === false) state.sidebarOpen = false;
  } catch { /* 忽略坏数据 */ }
}
export function toggleSidebar() {
  state.sidebarOpen = !state.sidebarOpen;
  localStorage.setItem(UI_KEY, JSON.stringify({ sidebarOpen: state.sidebarOpen }));
}

// ---------- toast（用 naive-ui 的独立 message API，不需在组件树里挂 provider） ----------
export function notify(text, kind = 'info') {
  if (kind === 'error') message.error(text);
  else if (kind === 'ok') message.success(text);
  else message.info(text);
}

// ---------- 数据加载 ----------
export async function loadSessions() {
  try {
    const list = await api.sessions();
    state.sessions = (list || []).filter((s) => !s.archived);
    state.archived = (list || []).filter((s) => s.archived);
    return true;
  } catch (err) {
    notify('会话列表加载失败：' + err.message, 'error');
    return false;
  }
}

export async function loadAgents() {
  try {
    state.agents = await api.agents();
    if (!state.agents.some((a) => a.id === state.newAgentId)) state.newAgentId = 'default';
    return true;
  } catch (err) {
    notify('Agent 列表加载失败：' + err.message, 'error');
    return false;
  }
}

export async function loadTools() {
  try {
    state.tools = await api.tools();
    return true;
  } catch (err) {
    notify('工具列表加载失败：' + err.message, 'error');
    return false;
  }
}

export async function loadChannels() {
  try {
    state.channels = await api.channels();
    // 选中的渠道被删后自动回落到默认
    if (state.selectedChannelId && !state.channels.some((c) => c.id === state.selectedChannelId)) {
      state.selectedChannelId = '';
      state.selectedModel = '';
    }
    return true;
  } catch (err) {
    notify('渠道列表加载失败：' + err.message, 'error');
    return false;
  }
}
// ---------- 会话 ----------
export async function openSession(id) {
  try {
    const data = await api.session(id);
    state.currentSessionId = data.sessionId;
    state.currentAgentId = data.agentId || 'default';
    state.view = 'chat'; // 打开会话即回到对话页
    // 投影出口（GET /api/sessions/{id} 带回；无此 key = 旧数据/无投影 → 高亮整体不展示，不报错）
    state.projection = data.projection || null;
    state.messages = (data.messages || []).map((m) => ({
      role: m.role,
      content: m.content,
      // 树坐标（会话树改造后新数据带；旧数据 null → 平铺兼容）
      entryId: m.entryId,
      parentId: m.parentId,
      createdAt: m.createdAt,
      reasoningContent: m.reasoningContent,
      requestedModel: m.requestedModel,
      servedModel: m.servedModel,
      usage: m.usage,
      finishReason: m.finishReason,
      trace: m.trace,
      // params_json 兼容两代格式：旧=纯数组（工具明细）；新={toolExecutions, timeline}（3-2 起含执行时间线）
      // user 行 params 是对象（参数快照），用 Array.isArray 防串
      toolExecutions: Array.isArray(m.params) ? m.params : (m.params && m.params.toolExecutions) || undefined,
      timeline: Array.isArray(m.params) ? undefined : (m.params && m.params.timeline) || undefined,
      // tool 行：工具名（params.toolName），调用链节点行徽章后展示
      toolName: (m.params && m.params.toolName) || undefined,
      params: m.params, // 下一个 map 的存根合成要用（历史上丢了这行，🔧 调用工具文案从未生效过）
    })).map((m) => {
      // 工具轮中间态入库后，会话里会出现“存根行”（assistant 空 content + params.toolCalls）：
      // 展示层合成一行紧凑文案，避免空气泡（原始 toolCalls 数据保留在 params 里不动）
      if (m.role === 'assistant' && !m.content && m.params && m.params.toolCalls) {
        return { ...m, content: '🔧 调用工具：' + m.params.toolCalls.map((t) => t.name).join(', ') };
      }
      return m;
    });
  } catch (err) {
    notify('加载会话失败：' + err.message, 'error');
  }
}

export function newSession() {
  state.currentSessionId = null;
  state.currentAgentId = null;
  state.messages = [];
  state.view = 'chat';
  state.focusIdx = null;
  state.projection = null;
}

export async function archiveSession(id) {
  try {
    await api.archive(id);
    if (id === state.currentSessionId) newSession();
    await loadSessions();
    notify('已归档', 'ok');
  } catch (err) {
    notify('归档失败：' + err.message, 'error');
  }
}

export async function restoreSession(id) {
  try {
    await api.restore(id);
    await loadSessions();
    notify('已恢复', 'ok');
  } catch (err) {
    notify('恢复失败：' + err.message, 'error');
  }
}

/** 选择新会话要绑定的 agent（会话创建时定型；已开始的会话不可切换，要换人设就开新会话）。 */
export function switchAgent(agentId) {
  if (!state.currentSessionId) {
    state.newAgentId = agentId;
  }
}

// ---------- 对话轮次组装（气泡按真实时间序连贯输出） ----------
/**
 * 把扁平消息行组装成对话轮次：每轮 = user 提问 + 段序列 + 最终回答。
 *
 * 【为什么要组装】多工具轮在会话树上是一串节点（点单存根行 → 工具结果行 → … → 最终回答行），
 * 直接逐行渲染会割裂（存根行/灰字回填各是一行）。用户期望的叙事顺序是：
 *   思考 → 工具调用1 → 结果 → 工具调用2 → 结果 → 思考 → 最终回答
 * 段模型（kind）：'action' = 一次工具行动（该跳思考 + 点单 + 结果）；最终行单独挂 turn.final。
 *
 * 【重复防护】回放时轮内已有存根/tool 行（action 段），最终行的 toolExecutions（展示附件）
 * 不再拆段；实时流没有中间态行，才从最终行的 toolExecutions 拆——两世界不重不漏。
 */
export function turnsOf(messages) {
  const turns = [];
  let cur = null;
  for (const m of messages) {
    if (m.role === 'user') {
      cur = { user: m, segments: [], final: null };
      turns.push(cur);
      continue;
    }
    if (!cur || m.role === 'event') continue; // 事件留痕不进气泡流
    if (m.role === 'tool') {
      // 工具结果行：按 toolCallId 配对到存根段内对应的那次点单；无 id 时填第一个空缺位
      const last = cur.segments[cur.segments.length - 1];
      if (last && last.kind === 'action') {
        const tid = m.params && m.params.toolCallId;
        let it = tid != null ? last.items.find((x) => x.callId === tid) : null;
        if (!it) it = last.items.find((x) => x.result == null) || last.items[0];
        if (it) {
          it.result = m.content;
          it.toolName = it.toolName || m.toolName;
        }
      }
      continue;
    }
    // assistant 行：点单存根行 → action 段（一跳可并行点多工具，每工具一个 item）；否则是最终行
    const isStub = (!m.content && m.params && m.params.toolCalls) || (m.content || '').startsWith('🔧 调用工具');
    if (isStub) {
      cur.segments.push({
        kind: 'action',
        reasoning: m.reasoningContent,
        items: ((m.params && m.params.toolCalls) || []).map((c) => ({
          callId: c.id,
          name: c.name,
          argsJson: c.argumentsJson,
          result: null,
        })),
      });
      continue;
    }
    const hasAction = cur.segments.some((s) => s.kind === 'action');
    if (!hasAction && m.toolExecutions && m.toolExecutions.length) {
      // 实时流：工具配对只在最终行上，拆成 action 段插在正文前（每工具一段，贴近发生序）
      m.toolExecutions.forEach((t) => cur.segments.push({
        kind: 'action',
        items: [{ callId: null, name: t.toolName, argsJson: t.argumentsJson, result: t.result }],
      }));
    }
    cur.final = m;
    // 回填中间跳的思考：点单存根行入库时不带 reasoning_content（只有最终行存了最后一跳的），
    // 各跳思考在 timeline 的 llm_call 响应原文里，按跳序对应回填（第 i 个 action 段 ← 第 i 跳）
    try {
      const llms = (((m.params || {}).timeline) || []).filter((x) => x.phase === 'llm_call');
      let li = 0;
      for (const seg of cur.segments) {
        if (seg.kind === 'action') {
          if (!seg.reasoning && llms[li]) seg.reasoning = extractReasoning(llms[li]);
          li++;
        }
      }
      // 最终跳思考：消息字段优先，缺了从最后一个 llm_call 兑底
      if (!((m.reasoningContent || '').trim()) && llms.length > li - 1 && li > 0) {
        cur.finalReasoning = extractReasoning(llms[li - 1]) || undefined;
      }
    } catch { /* timeline 形态异常不影响主流程 */ }
  }
  return turns;
}

/** 从 timeline 的 llm_call 条目提取该跳的思考（detail→responseBody 双层 JSON 嵌套）。 */
function extractReasoning(entry) {
  try {
    const det = typeof entry.detail === 'string' ? JSON.parse(entry.detail) : entry.detail;
    const rb = typeof det.responseBody === 'string' ? det.responseBody : JSON.stringify(det.responseBody || '');
    // 格式一：非流式标准 JSON，choices[0].message.reasoning_content
    try {
      const json = JSON.parse(rb);
      const rc = json && json.choices && json.choices[0] && json.choices[0].message && json.choices[0].message.reasoning_content;
      if (typeof rc === 'string' && rc.trim()) return rc;
    } catch { /* 不是单个 JSON → 流式 chunk 拼接，走下面 */ }
    // 格式二：流式 chunk 拼接（data: 行序列，stream:true 后的 trace 原文），逐块取 delta.reasoning_content
    let out = '';
    for (const line of rb.split('\n')) {
      const s = line.trim();
      if (!s.startsWith('data:') || s.includes('[DONE]')) continue;
      try {
        const c = JSON.parse(s.slice(5).trim());
        const d = c && c.choices && c.choices[0] && c.choices[0].delta && c.choices[0].delta.reasoning_content;
        if (typeof d === 'string') out += d;
      } catch { /* 坏行跳过不炸 */ }
    }
    return out.trim() || null;
  } catch {
    return null;
  }
}

// ---------- 发送 ----------
export async function send(text) {
  const message = String(text || '').trim();
  if (!message || state.sending) return;
  state.sending = true;

  const requestTime = nowTime();
  // 乐观插入：user 消息立即上屏；assistant 占位等回复（segments 流式分段，结构对齐回放渲染）
  state.messages.push({ role: 'user', content: message, createdAt: requestTime });
  const pendingIdx = state.messages.length;
  state.messages.push({ role: 'assistant', content: '', pending: true, progress: '思考中…',
    segments: [], curHop: 0, curReasoning: '', curContent: '', createdAt: requestTime });

  const payload = { sessionId: state.currentSessionId, message, ...collectParams() };
  if (!state.currentSessionId) payload.agentId = state.newAgentId;

  // 占位行状态：按跳分段渲染（段 = 该跳思考 + 工具卡，结构同回放），当前跳缓冲另列
  const m = state.messages[pendingIdx];
  const setProgress = (t) => { m.progress = t; };
  // 跳边界：把上一跳缓冲固化为段（thinking/正文并入该段，工具卡已由 tool_call_started 建段）
  const flushSeg = (hop) => {
    if (m.curReasoning || m.curContent) {
      m.segments.push({ kind: 'action', hop, reasoning: m.curReasoning || null,
        streamContent: m.curContent || null, items: [] });
      m.curReasoning = ''; m.curContent = '';
    }
  };

  try {
    const last = await api.chatStream(payload, (ev) => {
      switch (ev.type) {
        case 'ask_started':
          // 新会话首条：sessionId 立即回写（不等整轮结束，侧栏/续聊立即可用）
          if (ev.sessionId && !state.currentSessionId) {
            state.currentSessionId = ev.sessionId;
            state.currentAgentId = state.newAgentId;
          }
          break;
        case 'message_delta':
          // token 级打字机：跨跳先固化上一跳段，再追加当前跳缓冲
          if (m.curHop !== ev.hop) { flushSeg(m.curHop); m.curHop = ev.hop; }
          if (ev.deltaKind === 'reasoning') {
            m.curReasoning += ev.text;
            setProgress('思考中…');
          } else {
            m.curContent += ev.text;
            setProgress('生成回答中…');
          }
          break;
        case 'tool_call_started': {
          // 同跳并行点单 → 并入同段；新跳首个工具 → 当前缓冲（点单前思考）并入建段
          const lastSeg = m.segments[m.segments.length - 1];
          const item = { callId: ev.toolCallId, name: ev.toolName, argsJson: ev.argumentsJson, result: null, state: 'running' };
          if (lastSeg && lastSeg.hop === ev.hop) {
            lastSeg.items.push(item);
          } else {
            m.segments.push({ kind: 'action', hop: ev.hop, reasoning: m.curReasoning || null,
              streamContent: m.curContent || null, items: [item] });
            m.curReasoning = ''; m.curContent = '';
          }
          setProgress(`调用工具 ${ev.toolName}…`);
          break;
        }
        case 'tool_call_completed': {
          const seg = m.segments[m.segments.length - 1];
          const it = seg && (seg.items.find((x) => x.callId === ev.toolCallId) || seg.items[seg.items.length - 1]);
          if (it) { it.result = ev.resultPreview; it.state = ev.failed ? 'failed' : 'done'; }
          setProgress(`工具 ${ev.toolName} ${ev.failed ? '失败，重试/继续…' : '完成'}`);
          break;
        }
        case 'message_completed':
          // 跳边界由 message_delta/tool_call_* 的 hop 判断惰性固化，这里只更新进度文案
          setProgress(ev.kind === 'tool_calls' ? `第 ${ev.hop} 跳：模型点单中…` : `第 ${ev.hop} 跳：生成回答中…`);
          break;
        case 'tool_call_started':
          setProgress(`调用工具 ${ev.toolName}…`);
          break;
        case 'tool_call_completed':
          setProgress(`工具 ${ev.toolName} ${ev.failed ? '失败，重试/继续…' : '完成'}`);
          break;
        case 'budget_exceeded':
          setProgress(`已达工具循环上限（${ev.maxRounds} 跳），收尾中…`);
          break;
        case 'agent_failed':
          throw new Error(ev.message);
        default:
          break;
      }
    });

    if (!last || last.type !== 'agent_completed') {
      throw new Error('流意外结束：' + (last ? last.type : '无事件'));
    }
    const data = last.result;
    const mf = state.messages[pendingIdx];
    Object.assign(mf, {
      content: data.reply,
      pending: false,
      progress: null,
      segments: null,
      curHop: 0,
      curReasoning: null,
      curContent: null,
      reasoningContent: data.reasoningContent,
      requestedModel: data.requestedModel,
      servedModel: data.servedModel,
      usage: data.usage,
      finishReason: data.finishReason,
      trace: data.trace,
      toolExecutions: data.toolExecutions,
      timeline: data.timeline,
      createdAt: nowTime(),
      requestTime,
    });
    if (data.sessionId && !state.currentSessionId) {
      state.currentSessionId = data.sessionId;
      state.currentAgentId = data.agentId || state.newAgentId;
    }
    await loadSessions();
  } catch (err) {
    Object.assign(state.messages[pendingIdx], {
      content: '出错了：' + err.message,
      pending: false,
      progress: null,
      segments: null,
      curReasoning: null,
      curContent: null,
      error: true,
      createdAt: nowTime(),
    });
  } finally {
    state.sending = false;
  }
}

// ---------- 调用链（trace） ----------
/** 数据层：两种来源归一化（历史消息 vs 实时回复）。新增展示字段在这里补。 */
export function normalizeCall(m) {
  const elapsed = m.trace && m.trace.elapsedMillis != null ? m.trace.elapsedMillis : null;
  let requestTime = m.requestTime || null;
  const responseTime = m.createdAt || null;
  if (!requestTime && responseTime && elapsed != null) requestTime = shiftTime(responseTime, elapsed);
  return { ...m, elapsed, requestTime, responseTime };
}

export function callSystem(m) {
  return extractCallSystem(m.trace);
}
