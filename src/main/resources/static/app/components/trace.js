/**
 * 调用链视图（pi 风格重写）：会话节点按顺序列出，一条时间线到底。
 *
 * 【为什么重写】旧版堆了三层增强（树形缩进 / 耗时差徽章 / 投影高亮），视觉噪音大，
 * 且投影字段名对不上（前端读 entryIds、后端返回 nodeIds）导致高亮从未生效。
 * pi agent 的会话文件就是按顺序追加的节点列表——照这个心智模型来：
 *   用户输入 → 模型回复 → 用户输入 → …（活跃路径，其它分支不出现）
 *
 * 【数据源】GET /api/sessions/{id} 带回：
 * - messages：消息行（含树坐标 entryId、assistant 行携带 timeline 执行时间线）
 * - projection.nodeIds：活跃路径的节点顺序（leaf 回溯，历史 event 行已穿透）
 * 排序规则：有投影按 nodeIds 排（pi 语义）；旧数据无投影按存储序；刚发送还没刷新投影
 * 的新行追加在尾部（不丢信息）。
 *
 * 【层次】节点行永远平铺展开（会话事实）；单轮执行细节（模型调用原文 / 工具点单与结果 /
 * 落库动作）折叠在 assistant 节点的「本轮执行」里——要看协议原文再点开。
 */
import { computed, ref, nextTick } from '../vue.js';
import { state } from '../store.js';
import { prettyJson, copyText } from '../utils.js';

const PHASE_ICON = {
  user_in: 'user',
  llm_call: 'bot',
  tool_exec: 'wrench',
  assistant_saved: 'database',
};

/**
 * 流式 chunk 拼接 → 重组为非流式形态的完整应答（学习对照：这就是服务端非流式时替你攒好的成品）。
 * 逐块取 delta 增量拼接；tool_calls 按 index 拼（兼容一次全量与碎片渐进两种形态）。
 */
function assembleStreamResponse(raw) {
  const out = { model: null,
    message: { role: 'assistant', reasoning_content: null, content: null, tool_calls: null },
    finish_reason: null, usage: null };
  const args = {};
  const calls = {};
  for (const line of String(raw).split('\n')) {
    const s = line.trim();
    if (!s.startsWith('data:') || s.includes('[DONE]')) continue;
    try {
      const c = JSON.parse(s.slice(5).trim());
      if (!out.model && c.model) out.model = c.model;
      const ch = c.choices && c.choices[0];
      if (ch) {
        const d = ch.delta || {};
        if (typeof d.reasoning_content === 'string') out.message.reasoning_content = (out.message.reasoning_content || '') + d.reasoning_content;
        if (typeof d.content === 'string') out.message.content = (out.message.content || '') + d.content;
        for (const tc of d.tool_calls || []) {
          const i = tc.index || 0;
          calls[i] = calls[i] || { id: null, name: null };
          if (tc.id) calls[i].id = tc.id;
          if (tc.function && tc.function.name) calls[i].name = tc.function.name;
          if (tc.function && typeof tc.function.arguments === 'string') args[i] = (args[i] || '') + tc.function.arguments;
        }
        if (ch.finish_reason) out.finish_reason = ch.finish_reason;
      }
      if (c.usage) out.usage = c.usage;
    } catch { /* 坏行跳过不炸 */ }
  }
  const idxs = Object.keys(calls).sort();
  if (idxs.length) {
    out.message.tool_calls = idxs.map(i => ({ id: calls[i].id, type: 'function',
      function: { name: calls[i].name, arguments: args[i] || '' } }));
  }
  if (!out.message.reasoning_content) delete out.message.reasoning_content;
  if (out.message.content == null && !out.message.tool_calls) delete out.message.content;
  if (!out.message.tool_calls) delete out.message.tool_calls;
  return out;
}

function isStreamBody(raw) {
  return typeof raw === 'string' && (raw.startsWith('data:') || raw.includes('\ndata:'));
}

export const TraceView = {
  template: `
    <div class="trace-view">
      <div v-if="!nodes.length" class="detail-empty">
        还没有对话 —— 发送第一条消息后，这里会按顺序列出会话节点
      </div>

      <template v-else>
        <div class="trace-stats">
          <span class="tl-chip">节点 {{ nodes.length }}</span>
          <span class="tl-chip" v-if="totalTok">总 tokens {{ totalTok }}</span>
          <span class="tl-chip dim" title="活跃路径 = 从当前叶子回溯到根，其它分支不出现">按顺序 · 活跃路径</span>
        </div>

        <div class="trace-list">
          <template v-for="(n, idx) in nodes" :key="n.entryId || 'rt' + idx">
            <!-- 节点行：会话树上的一个既成事实，平铺；执行细节收进行尾入口 -->
            <div class="trace-line" :class="n.role" :ref="(el) => registerLine(idx, el)">
              <span class="role-badge" :class="n.role">{{ n.role }}</span>
              <span class="tool-name-inline" v-if="n.toolName">{{ n.toolName }}</span>
              <span class="content">{{ n.content }}</span>
              <span class="tl-chip" v-if="n.tokens">{{ n.tokens }} tok</span>
              <button class="turn-link" v-if="n.timeline && n.timeline.length"
                      title="查看本轮执行细节（模型调用原文 / 工具点单与结果）"
                      @click="openTurn(n)">本轮完成 {{ n.timeline.length }} 步骤</button>
              <span class="tl-time">{{ shortTime(n.createdAt) }}</span>
            </div>
          </template>
        </div>

        <!-- 本轮执行弹窗：从节点流里分离出去，点行尾入口才出现 -->
        <n-modal v-model:show="showTurn" preset="card" style="max-width: 780px;"
                 :title="'本轮执行 · ' + (turnNode && turnNode.timeline ? turnNode.timeline.length : 0) + ' 步'">
          <div class="call-body">
            <details v-for="(e, ti) in (turnNode && turnNode.timeline ? turnNode.timeline : [])" :key="ti" class="raw-step">
              <summary>
                <span class="tl-node" :class="'ph-' + e.phase" :title="e.phase">
                  <luc-icon :name="PHASE_ICON[e.phase] || 'circle'" :size="11"/>
                </span>
                <span class="step-title">{{ e.title }}</span>
                <span class="tl-chip status" v-if="statusOf(e)" :class="statusOf(e).cls">{{ statusOf(e).label }}</span>
                <span class="tl-chip" v-if="httpOf(e) != null">HTTP {{ httpOf(e) }}</span>
                <span class="tl-chip" v-if="elapsedOf(e) != null">上游 {{ (elapsedOf(e)/1000).toFixed(2) }}s</span>
                <span class="tl-time">{{ shortTime(e.at) }}</span>
              </summary>
              <!-- 模型调用：请求/应答分 tab 看各自的 JSON；其他步骤原样 JSON -->
              <template v-if="e.phase === 'llm_call' && traceOf(e)">
                <div class="llm-tabs">
                  <button class="llm-tab" :class="{ on: tabFor(e, ti) === 'req' }" @click="setTab(e, ti, 'req')">请求</button>
                  <button class="llm-tab" :class="{ on: tabFor(e, ti) === 'resp' }" @click="setTab(e, ti, 'resp')">应答（重组）</button>
                  <button v-if="isStream(e)" class="llm-tab" :class="{ on: tabFor(e, ti) === 'raw' }" @click="setTab(e, ti, 'raw')">chunk 原文</button>
                  <button class="llm-tab copy" @click="copyStep(e)">复制</button>
                </div>
                <pre>{{ respPane(e, ti) }}</pre>
              </template>
              <pre v-else>{{ detailText(e) }}</pre>
            </details>
          </div>
        </n-modal>
      </template>
    </div>
  `,
  setup() {
    const lineEls = new Map();
    const showTurn = ref(false); // 本轮执行弹窗开关
    const turnNode = ref(null); // 当前查看的 assistant 节点
    const llmTabs = ref({}); // 弹窗内模型调用步骤的 tab 状态（键=entryId:步骤序号，值='req'|'resp'）
    /** 打开某轮的执行弹窗。 */
    function openTurn(n) { turnNode.value = n; showTurn.value = true; }
    function registerLine(idx, el) {
      if (el) lineEls.set(idx, el); else lineEls.delete(idx);
    }
    return { state, PHASE_ICON, lineEls, registerLine, showTurn, turnNode, openTurn, llmTabs };
  },
  computed: {
    /**
     * 顺序节点列表：
     * 1. 剔除 event 留痕行（历史遗留，投影已穿透，节点序列里不出现）；
     * 2. 有投影 → 按 projection.nodeIds（活跃路径）排序；
     * 3. 无投影（旧数据）→ 按存储序；
     * 4. 刚发送还没刷新投影的实时行 → 追加尾部。
     */
    nodes() {
      const msgs = state.messages.filter((m) => m.role !== 'event');
      const ids = state.projection && Array.isArray(state.projection.nodeIds) ? state.projection.nodeIds : null;
      if (!ids || !ids.length) {
        return msgs;
      }
      const byId = new Map(msgs.filter((m) => m.entryId).map((m) => [m.entryId, m]));
      const ordered = ids.map((id) => byId.get(id)).filter(Boolean);
      const inPath = new Set(ids);
      const rest = msgs.filter((m) => m.entryId && !inPath.has(m.entryId));
      return ordered.concat(rest);
    },
    totalTok() {
      return state.messages.reduce((s, m) => s + ((m.usage && m.usage.totalTokens) || 0), 0);
    },
  },
  watch: {
    /** 从气泡「查看调用链」跳转：滚动定位到对应节点并短暂高亮。 */
    'state.focusIdx': {
      async handler(idx) {
        if (idx == null) return;
        await nextTick();
        const el = this.lineEls.get(idx);
        if (el && el.scrollIntoView) {
          el.scrollIntoView({ behavior: 'smooth', block: 'center' });
          el.classList.add('flash');
          setTimeout(() => el.classList.remove('flash'), 1600);
        }
      },
      immediate: true,
    },
  },
  methods: {
    shortTime(t) { return t ? String(t).slice(11, 19) : ''; },
    // ---- timeline 条目（折叠在 assistant 节点下）的摘要字段 ----
    traceOf(e) {
      if (e.phase !== 'llm_call' || !e.detail) return null;
      try { return JSON.parse(e.detail); } catch { return null; }
    },
    httpOf(e) { const t = this.traceOf(e); return t ? t.httpStatus : null; },
    elapsedOf(e) { const t = this.traceOf(e); return t ? t.elapsedMillis : null; },
    statusOf(e) {
      if (e.phase === 'llm_call') {
        const t = this.traceOf(e);
        if (!t || t.httpStatus == null) return null;
        const ok = t.httpStatus >= 200 && t.httpStatus < 300;
        return { cls: ok ? 'ok' : 'fail', label: ok ? '成功' : '失败 ' + t.httpStatus };
      }
      if (e.phase === 'tool_exec' && e.detail) {
        const ok = !e.detail.includes('工具执行失败') && !e.detail.includes('未知工具');
        return { cls: ok ? 'ok' : 'fail', label: ok ? '成功' : '失败' };
      }
      return null;
    },
    /** 弹窗 llm_call 步骤的 tab：读写状态，默认看请求。 */
    tabKey(e, ti) { return (this.turnNode && this.turnNode.entryId || 't') + ':' + ti; },
    tabFor(e, ti) { return this.llmTabs[this.tabKey(e, ti)] || 'req'; },
    setTab(e, ti, which) { this.llmTabs[this.tabKey(e, ti)] = which; },
    reqJson(e) {
      const t = this.traceOf(e);
      return t && t.requestBody ? prettyJson(t.requestBody) : '（无请求数据）';
    },
    respJson(e) {
      const t = this.traceOf(e);
      if (!t || !t.responseBody) return '（无应答数据）';
      // 流式 chunk 拼接 → 重组为完整应答（与非流式形态对齐）；标准 JSON 原样展示
      return isStreamBody(t.responseBody) ? prettyJson(assembleStreamResponse(t.responseBody)) : prettyJson(t.responseBody);
    },
    isStream(e) {
      const t = this.traceOf(e);
      return !!(t && isStreamBody(t.responseBody));
    },
    /** 应答窗格：req→请求；resp→重组视图；raw→chunk 原文（仅流式有） */
    respPane(e, ti) {
      const tab = this.tabFor(e, ti);
      if (tab === 'req') return this.reqJson(e);
      if (tab === 'raw') {
        const t = this.traceOf(e);
        return t && t.responseBody ? prettyJson(t.responseBody) : '（无应答数据）';
      }
      return this.respJson(e);
    },
    /** 条目原文：模型调用拆请求/响应两段；其余原样（JSON 美化）。 */
    detailText(e) {
      if (e.phase === 'llm_call') {
        const t = this.traceOf(e);
        if (!t) return e.detail || '（无数据）';
        return '── 请求原文 ──\n' + (t.requestBody ? prettyJson(t.requestBody) : '（无）')
          + '\n\n── 响应原文 ──\n' + (t.responseBody ? prettyJson(t.responseBody) : '（无）');
      }
      return prettyJson(e.detail) || e.detail || '（无数据）';
    },
    async copyStep(e) {
      if (e.detail) await copyText(e.detail);
    },
  },
};
