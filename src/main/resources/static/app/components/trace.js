/**
 * 调用链视图（trace）：从"只显示最后一跳"升级为完整执行时间线（3-2 可观测性）。
 *
 * 每轮提问的真实执行序列（由后端 TimelineEntry 按发生顺序提供）：
 *   用户提问入库 → 模型调用 #1（请求/响应原文） → 工具执行（点单+结果）
 *   → 模型调用 #2（回填后再问）→ … → AI 回复入库
 *
 * 每条标注存储位置：🟢 db = 已落库（数据库能查）；🟡 log = 仅应用日志；⚪ memory = 仅随响应返回。
 * 排查问题的第一问"这个现象去哪查"，时间线直接给出答案。
 *
 * 【本单三层增强】
 * L1 视觉树化：连接线 + 节点标记 + 可折叠展开（工具块默认折叠；旧数据无 parentId → 平铺兼容）。
 * L2 时序增强：相邻动作间隔耗时（毫秒/秒自适应）+ 成功/失败状态 + 工具块"点单参数↔执行结果"配对。
 * L3 投影高亮：session 响应携带 projection（leaf 回溯链实际进入模型上下文的 entryId），
 *   消息行标注 🎯 上下文内 / 上下文外，回答"模型看到了什么"；无 projection（旧数据）不展示。
 */
import { computed, ref, nextTick } from '../vue.js';
import { state, normalizeCall, callSystem } from '../store.js';
import { prettyJson, copyText } from '../utils.js';

const PHASE_ICON = {
  user_in: 'user',
  llm_call: 'bot',
  tool_exec: 'wrench',
  assistant_saved: 'database',
};

/** tool_exec 详情里点单与结果的分隔行（后端 ChatAppService.execDetail 拼接格式，前端不硬编码第二份协议）。 */
const TOOL_RESULT_SEP = '\n---- 执行结果 ----\n';

export const TraceView = {
  template: `
    <div class="trace-view">
      <div v-if="!state.messages.length" class="detail-empty">
        还没有对话 —— 发送第一条消息后，这里会出现从开始到结束的完整调用链
      </div>

      <template v-else>
        <div class="trace-stats">
          <span class="tl-chip">提问 {{ userCount }} 次</span>
          <span class="tl-chip">模型调用 {{ llmCalls }} 次</span>
          <span class="tl-chip">上游总耗时 {{ (totalMs/1000).toFixed(2) }}s</span>
          <span class="tl-chip" v-if="totalTok">总 tokens {{ totalTok }}</span>
          <span class="tl-chip proj-stat" v-if="hasProjection" title="本轮投影：leaf 回溯链中实际发给模型的上下文条数">🎯 上下文 {{ projCount }} 条</span>
          <button class="tl-toggle-btn" @click="toggleExpand">{{ expandAll ? '收起全部' : '展开全部' }}</button>
        </div>

        <div class="trace-list">
          <template v-for="(m, idx) in state.messages" :key="idx">
            <!-- assistant 行之前：本轮时间线（user_in / llm_call / tool_exec）；按 parentId 缩进成因果树（旧数据无 parentId → 平铺） -->
            <template v-for="(e, ti) in beforeSaved(idx)" :key="idx + '-' + ti">
              <details class="trace-call tl-entry"
                       :class="[depthOf(e, idx) > 0 ? 'tl-child' : 'tl-root', 'ph-' + e.phase]"
                       :data-call-idx="idx" :open="isOpen(idx, ti)" :style="entryIndent(e, idx)">
                <summary>
                  <span class="tl-node" :title="e.phase"><luc-icon :name="PHASE_ICON[e.phase] || 'circle'" :size="12"/></span>
                  <span class="role-badge call"><luc-icon :name="PHASE_ICON[e.phase] || 'circle'" :size="13"/> {{ e.title }}</span>
                  <span class="tl-chip storage" :class="e.storage"
                        :title="e.storageNote || ''"><span class="st-dot"></span>{{ storageLabel(e.storage) }}</span>
                  <span class="tl-chip status" v-if="statusOf(e)" :class="statusOf(e).cls">{{ statusOf(e).label }}</span>
                  <span class="tl-chip sys" v-if="sysOfEntry(e)" :title="sysOfEntry(e)">system: {{ brief(sysOfEntry(e)) }}</span>
                  <span class="tl-chip" v-if="httpOfEntry(e)">HTTP {{ httpOfEntry(e) }}</span>
                  <span class="tl-chip" v-if="elapsedOfEntry(e) != null">上游 {{ (elapsedOfEntry(e)/1000).toFixed(2) }}s</span>
                  <span class="tl-chip" v-if="tokOfEntry(e) != null">{{ tokOfEntry(e) }} tok</span>
                  <span class="tl-chip delta" v-if="deltaOf(idx, e) != null"
                        :title="'距上一动作 ' + deltaLabel(deltaOf(idx, e))">⏱ {{ deltaLabel(deltaOf(idx, e)) }}</span>
                  <span class="tl-time">{{ shortTime(e.at) }}</span>
                </summary>
                <div class="call-body">
                  <div class="raw-block" v-if="e.storageNote">
                    <div class="raw-head">存储位置</div>
                    <pre>{{ e.storageNote }}</pre>
                  </div>
                  <!-- L2 工具块：点单参数↔执行结果逐对展示（解析失败回退原文） -->
                  <template v-if="e.phase === 'tool_exec' && toolPairsOf(e).length">
                    <div class="tool-pair" v-for="(p, pi) in toolPairsOf(e)" :key="pi">
                      <div class="raw-block">
                        <div class="raw-head">
                          点单参数 · {{ p.name }}
                          <button class="copy-btn" @click.prevent="copyPair(p.args)">复制</button>
                        </div>
                        <pre>{{ prettyJsonText(p.args) }}</pre>
                      </div>
                      <div class="raw-block" :class="p.ok ? 'result-ok' : 'result-fail'">
                        <div class="raw-head">
                          执行结果
                          <span class="tl-chip status" :class="p.ok ? 'ok' : 'fail'">{{ p.ok ? '成功' : '失败' }}</span>
                          <button class="copy-btn" @click.prevent="copyPair(p.result)">复制</button>
                        </div>
                        <pre>{{ p.result || '（空）' }}</pre>
                      </div>
                    </div>
                  </template>
                  <div class="raw-block" v-else-if="e.detail">
                    <div class="raw-head">
                      {{ e.phase === 'llm_call' ? '调用原文（请求体 + 响应体）' : '点单原文与执行结果' }}
                      <button class="copy-btn" @click.prevent="copyDetail(e)">复制</button>
                    </div>
                    <pre>{{ detailText(e) }}</pre>
                  </div>
                  <div class="raw-block" v-if="!e.detail">
                    <div class="raw-head">详情</div><pre>（该动作无协议原文）</pre>
                  </div>
                </div>
              </details>
            </template>

            <!-- 消息行（L3：在投影链上 = 模型本轮真实看到的上下文，高亮标注） -->
            <div class="trace-line" :class="[m.role, { flash: focusIdx === idx, 'proj-hit': inProjection(m) }]">
              <span class="role-badge" :class="m.role">{{ m.role }}</span>
              <span class="content">{{ m.content }}</span>
              <span class="tl-chip proj in" v-if="inProjection(m)"
                    title="在投影链上：这一轮实际发给了模型（leaf 回溯 − 滑窗截断 − 事件留痕）">🎯 上下文内</span>
              <span class="tl-chip proj out" v-else-if="outOfProjection(m)"
                    title="不在投影链上：其它分支 / 被滑动窗口截断 / 事件留痕，本轮没有发给模型">上下文外</span>
              <span class="tl-chip storage db" title="消息本体落库：chat_message 表"><span class="st-dot"></span>已落库</span>
              <span class="tl-time">{{ m.createdAt || '' }}</span>
            </div>

            <!-- assistant 行之后：assistant_saved（回复落库动作） -->
            <details v-for="(e, ti) in savedOnly(idx)" :key="'s' + idx + '-' + ti" class="trace-call tl-entry"
                     :class="['ph-' + e.phase, depthOf(e, idx) > 0 ? 'tl-child' : 'tl-root']" :open="expandAll">
              <summary>
                <span class="tl-node"><luc-icon name="database" :size="12"/></span>
                <span class="role-badge call"><luc-icon name="database" :size="13"/> {{ e.title }}</span>
                <span class="tl-chip storage db" :title="e.storageNote"><span class="st-dot"></span>{{ storageLabel(e.storage) }}</span>
                <span class="tl-chip delta" v-if="deltaOf(idx, e) != null" :title="'距上一动作 ' + deltaLabel(deltaOf(idx, e))">⏱ {{ deltaLabel(deltaOf(idx, e)) }}</span>
                <span class="tl-time">{{ shortTime(e.at) }}</span>
              </summary>
              <div class="call-body"><div class="raw-block">
                <div class="raw-head">存储位置</div><pre>{{ e.storageNote }}</pre>
              </div></div>
            </details>
          </template>
        </div>
      </template>
    </div>
  `,
  setup() {
    const callEls = new Map();
    const focusIdx = computed(() => state.focusIdx);
    // 展开全部/收起全部：绑定值变化时 details 的 open 才会被 patch——用户手动开合不受影响（Vue 跳过相同 attr）
    const expandAll = ref(false);
    function toggleExpand() { expandAll.value = !expandAll.value; }
    return { state, focusIdx, callEls, registerCall, PHASE_ICON, expandAll, toggleExpand, prettyJson, copyText };
    function registerCall(idx, el) {
      if (el) callEls.set(idx, el); else callEls.delete(idx);
    }
  },
  computed: {
    userCount() { return state.messages.filter((m) => m.role === 'user').length; },
    llmCalls() { return state.messages.reduce((s, m) => s + (m.timeline || []).filter((e) => e.phase === 'llm_call').length, 0); },
    totalMs() {
      // 优先从时间线累加（多跳真实总耗时）；旧会话无时间线回退到最后一跳 trace
      let total = 0, usedTimeline = false;
      for (const m of state.messages) {
        const tl = m.timeline || [];
        if (tl.some((e) => e.phase === 'llm_call')) {
          usedTimeline = true;
          for (const e of tl) if (e.phase === 'llm_call') total += this.elapsedOfEntry(e) || 0;
        } else {
          total += (m.trace && m.trace.elapsedMillis) || 0;
        }
      }
      return usedTimeline ? total : state.messages.reduce((s, m) => s + ((m.trace && m.trace.elapsedMillis) || 0), 0);
    },
    totalTok() { return state.messages.reduce((s, m) => s + ((m.usage && m.usage.totalTokens) || 0), 0); },
    hasProjection() { return !!(state.projection && Array.isArray(state.projection.entryIds)); },
    projCount() { return this.hasProjection ? state.projection.entryIds.length : 0; },
  },
  watch: {
    'state.focusIdx': {
      async handler(idx) {
        if (idx == null) return;
        await nextTick();
        const node = this.callEls.get(idx);
        if (node && node.scrollIntoView) node.scrollIntoView({ behavior: 'smooth', block: 'center' });
      },
      immediate: true,
    },
  },
  methods: {
    /** 树缩进：沿 parentId 上溯计深度（每层 18px）。旧数据无 id/parentId → 0 层平铺，向后兼容；防环上限 12 层。 */
    depthOf(e, idx) {
      if (!e || !e.parentId) return 0;
      const tl = (state.messages[idx] || {}).timeline || [];
      const byId = new Map(tl.filter((x) => x.id).map((x) => [x.id, x]));
      let depth = 0;
      let cur = e;
      while (cur && cur.parentId && byId.has(cur.parentId) && depth < 12) {
        cur = byId.get(cur.parentId);
        depth += 1;
      }
      return depth;
    },
    entryIndent(e, idx) {
      const depth = this.depthOf(e, idx);
      return depth ? { marginLeft: depth * 18 + 'px' } : null;
    },
    /** 该 assistant 消息携带的时间线中，落库标记之前的部分（user_in/llm_call/tool_exec）。 */
    beforeSaved(idx) {
      return (state.messages[idx].timeline || []).filter((e) => e.phase !== 'assistant_saved');
    },
    savedOnly(idx) {
      return (state.messages[idx].timeline || []).filter((e) => e.phase === 'assistant_saved');
    },
    /** 默认：工具块等全部折叠，只展开首轮第一条（工具轮细节点开看）+「展开全部」时可全开。 */
    isOpen(idx, ti) { return this.expandAll || state.focusIdx === idx || (idx === 0 && ti === 0); },
    storageLabel(s) { return s === 'db' ? '已落库' : s === 'log' ? '仅日志' : '仅内存'; },
    shortTime(at) { return at ? String(at).slice(11, 19) : '—'; },
    // llm_call 的 detail 是 LlmCallTrace JSON，顺带提取 system/http/耗时/tokens 展示在 summary
    traceOfEntry(e) {
      if (e.phase !== 'llm_call' || !e.detail) return null;
      try { return JSON.parse(e.detail); } catch { return null; }
    },
    sysOfEntry(e) { const t = this.traceOfEntry(e); if (!t || !t.requestBody) return null; return callSystem({ trace: t }); },
    httpOfEntry(e) { const t = this.traceOfEntry(e); return t ? t.httpStatus : null; },
    elapsedOfEntry(e) { const t = this.traceOfEntry(e); return t ? t.elapsedMillis : null; },
    tokOfEntry(e) {
      const t = this.traceOfEntry(e);
      if (!t || !t.responseBody) return null;
      try { return JSON.parse(t.responseBody)?.usage?.total_tokens ?? null; } catch { return null; }
    },
    detailText(e) {
      if (e.phase === 'llm_call') {
        const t = this.traceOfEntry(e);
        if (!t) return e.detail || '无数据';
        return '── 请求原文（requestBody）──\n' + (t.requestBody ? prettyJson(t.requestBody) : '无')
          + '\n\n── 响应原文（responseBody）──\n' + (t.responseBody ? prettyJson(t.responseBody) : '无');
      }
      return prettyJson(e.detail) || '无数据';
    },
    async copyDetail(e) {
      if (e.detail) await copyText(e.detail);
    },
    brief(s) { return s.length > 24 ? s.slice(0, 24) + '…' : s; },

    // ---- L2 时序增强 ----
    /** 相邻动作间隔：本条 at − 前一条 at（毫秒）。首条/缺时间戳/时钟回拨返回 null（不显示）。 */
    deltaOf(idx, e) {
      const tl = (state.messages[idx] || {}).timeline || [];
      const i = tl.indexOf(e);
      if (i <= 0) return null;
      const prev = tl[i - 1];
      if (!prev || !prev.at || !e.at) return null;
      const d = new Date(e.at) - new Date(prev.at);
      return Number.isFinite(d) && d >= 0 ? d : null;
    },
    /** 耗时自适应：<1s 显示毫秒，否则秒（两位小数）。 */
    deltaLabel(ms) {
      if (ms == null) return '';
      return ms < 1000 ? '+' + ms + 'ms' : '+' + (ms / 1000).toFixed(2) + 's';
    },
    /** 成功/失败：llm_call 看 HTTP 2xx；tool_exec 看配对结果前缀。user_in/assistant_saved 无状态概念 → null。 */
    statusOf(e) {
      if (e.phase === 'llm_call') {
        const t = this.traceOfEntry(e);
        if (!t || t.httpStatus == null) return null;
        const ok = t.httpStatus >= 200 && t.httpStatus < 300;
        return { cls: ok ? 'ok' : 'fail', label: ok ? '成功' : '失败 ' + t.httpStatus };
      }
      if (e.phase === 'tool_exec') {
        const pairs = this.toolPairsOf(e);
        if (!pairs.length) return null;
        return pairs.every((p) => p.ok) ? { cls: 'ok', label: '成功' } : { cls: 'fail', label: '失败' };
      }
      return null;
    },
    /**
     * 工具块配对解析：detail = <toolCalls JSON> + "---- 执行结果 ----" + 逐行 "工具名 -> 结果"。
     * 结果可能含换行，按「下一个已知工具名行」归界；解析失败返回 []（回退原文展示，不报错）。
     */
    toolPairsOf(e) {
      if (e.phase !== 'tool_exec' || !e.detail) return [];
      const si = e.detail.indexOf(TOOL_RESULT_SEP);
      if (si < 0) return [];
      let calls;
      try { calls = JSON.parse(e.detail.slice(0, si)); } catch { return []; }
      if (!Array.isArray(calls) || !calls.length) return [];
      const lines = e.detail.slice(si + TOOL_RESULT_SEP.length).split('\n');
      const isResultLine = (l) => calls.some((c) => c && c.name && l.startsWith(c.name + ' -> '));
      return calls.map((c) => {
        const name = (c && c.name) || '?';
        const startIdx = lines.findIndex((l) => l.startsWith(name + ' -> '));
        if (startIdx < 0) return { name, args: (c && c.argumentsJson) || '', result: '', ok: false };
        let endIdx = lines.length;
        for (let j = startIdx + 1; j < lines.length; j++) {
          if (isResultLine(lines[j])) { endIdx = j; break; }
        }
        const result = lines.slice(startIdx, endIdx).join('\n').replace(/^[^>]*->\s*/, '');
        const ok = !result.startsWith('工具执行失败') && !result.startsWith('未知工具');
        return { name, args: (c && c.argumentsJson) || '', result, ok };
      });
    },
    prettyJsonText(s) { return prettyJson(s) || s || '（空）'; },
    async copyPair(text) { await copyText(text); },

    // ---- L3 投影高亮 ----
    inProjection(m) {
      return !!(m.entryId && this.hasProjection && state.projection.entryIds.includes(m.entryId));
    },
    /** 只有"有投影数据 + 行有树坐标 + 不在链上"才标外（旧数据/实时新行不标，不误导）。 */
    outOfProjection(m) {
      return this.hasProjection && !!m.entryId && !this.inProjection(m);
    },
  },
};
