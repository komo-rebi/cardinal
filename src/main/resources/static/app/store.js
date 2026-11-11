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

const PARAM_IDS = ['model', 'system', 'temperature', 'top_p', 'max_tokens', 'n', 'presence_penalty', 'frequency_penalty', 'seed', 'stop'];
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

/** 会话内切换 agent：成功则在消息流里插一条 event 留痕（system 为什么变，时间线上要有因果）。 */
export async function switchAgent(agentId) {
  if (!state.currentSessionId) {
    state.newAgentId = agentId;
    return;
  }
  try {
    const data = await api.switchAgent(state.currentSessionId, agentId);
    state.currentAgentId = data.agentId;
    if (data.event) {
      state.messages.push({ role: 'event', content: data.event, createdAt: nowTime() });
    }
  } catch (err) {
    notify('切换失败：' + err.message, 'error');
  }
}

// ---------- 发送 ----------
export async function send(text) {
  const message = String(text || '').trim();
  if (!message || state.sending) return;
  state.sending = true;

  const requestTime = nowTime();
  // 乐观插入：user 消息立即上屏；assistant 占位等回复
  state.messages.push({ role: 'user', content: message, createdAt: requestTime });
  const pendingIdx = state.messages.length;
  state.messages.push({ role: 'assistant', content: '', pending: true, createdAt: requestTime });

  const payload = { sessionId: state.currentSessionId, message, ...collectParams() };
  if (!state.currentSessionId) payload.agentId = state.newAgentId;

  try {
    const data = await api.chat(payload);
    const m = state.messages[pendingIdx];
    Object.assign(m, {
      content: data.reply,
      pending: false,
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
