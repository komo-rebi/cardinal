/**
 * 调用链视图（trace）：从"只显示最后一跳"升级为完整执行时间线（3-2 可观测性）。
 *
 * 每轮提问的真实执行序列（由后端 TimelineEntry 按发生顺序提供）：
 *   用户提问入库 → 模型调用 #1（请求/响应原文） → 工具执行（点单+结果）
 *   → 模型调用 #2（回填后再问）→ … → AI 回复入库
 *
 * 每条标注存储位置：🟢 db = 已落库（数据库能查）；🟡 log = 仅应用日志；⚪ memory = 仅随响应返回。
 * 排查问题的第一问"这个现象去哪查"，时间线直接给出答案。
 */
import { computed, nextTick } from '../vue.js';
import { state, normalizeCall, callSystem } from '../store.js';
import { prettyJson, copyText } from '../utils.js';

const PHASE_ICON = {
  user_in: 'user',
  llm_call: 'bot',
  tool_exec: 'wrench',
  assistant_saved: 'database',
};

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
        </div>

        <div class="trace-list">
          <template v-for="(m, idx) in state.messages" :key="idx">
            <!-- assistant 行之前：本轮时间线（user_in / llm_call / tool_exec） -->
            <!-- assistant 行之前：本轮时间线（user_in / llm_call / tool_exec）；按 parentId 缩进成因果树（旧数据无 parentId → 平铺） -->
            <template v-for="(e, ti) in beforeSaved(idx)" :key="idx + '-' + ti">
              <details class="trace-call tl-entry" :data-call-idx="idx" :open="isOpen(idx, ti)" :style="entryIndent(e, idx)">
                <summary>
                  <span class="role-badge call"><luc-icon :name="PHASE_ICON[e.phase] || 'circle'" :size="13"/> {{ e.title }}</span>
                  <span class="tl-chip storage" :class="e.storage"
                        :title="e.storageNote || ''"><span class="st-dot"></span>{{ storageLabel(e.storage) }}</span>
                  <span class="tl-chip sys" v-if="sysOfEntry(e)" :title="sysOfEntry(e)">system: {{ brief(sysOfEntry(e)) }}</span>
                  <span class="tl-chip" v-if="httpOfEntry(e)">HTTP {{ httpOfEntry(e) }}</span>
                  <span class="tl-chip" v-if="elapsedOfEntry(e) != null">上游 {{ (elapsedOfEntry(e)/1000).toFixed(2) }}s</span>
                  <span class="tl-chip" v-if="tokOfEntry(e) != null">{{ tokOfEntry(e) }} tok</span>
                  <span class="tl-time">{{ shortTime(e.at) }}</span>
                </summary>
                <div class="call-body">
                  <div class="raw-block" v-if="e.storageNote">
                    <div class="raw-head">存储位置</div>
                    <pre>{{ e.storageNote }}</pre>
                  </div>
                  <div class="raw-block" v-if="e.detail">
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

            <!-- 消息行 -->
            <div class="trace-line" :class="[m.role, { flash: focusIdx === idx }]">
              <span class="role-badge" :class="m.role">{{ m.role }}</span>
              <span class="content">{{ m.content }}</span>
              <span class="tl-chip storage db" title="消息本体落库：chat_message 表"><span class="st-dot"></span>已落库</span>
              <span class="tl-time">{{ m.createdAt || '' }}</span>
            </div>

            <!-- assistant 行之后：assistant_saved（回复落库动作） -->
            <details v-for="(e, ti) in savedOnly(idx)" :key="'s' + idx + '-' + ti" class="trace-call tl-entry">
              <summary>
                <span class="role-badge call"><luc-icon name="database" :size="13"/> {{ e.title }}</span>
                <span class="tl-chip storage db" :title="e.storageNote"><span class="st-dot"></span>{{ storageLabel(e.storage) }}</span>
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
    return { state, focusIdx, callEls, registerCall, PHASE_ICON };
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
    depthOf(e, list) {
      if (!e || !e.parentId) return 0;
      const byId = new Map((list || []).filter((x) => x.id).map((x) => [x.id, x]));
      let depth = 0;
      let cur = e;
      while (cur && cur.parentId && byId.has(cur.parentId) && depth < 12) {
        cur = byId.get(cur.parentId);
        depth += 1;
      }
      return depth;
    },
    entryIndent(e, idx) {
      const depth = this.depthOf(e, (state.messages[idx] || {}).timeline);
      return depth ? { marginLeft: depth * 18 + 'px' } : null;
    },
    /** 该 assistant 消息携带的时间线中，落库标记之前的部分（user_in/llm_call/tool_exec）。 */
    beforeSaved(idx) {
      return (state.messages[idx].timeline || []).filter((e) => e.phase !== 'assistant_saved');
    },
    savedOnly(idx) {
      return (state.messages[idx].timeline || []).filter((e) => e.phase === 'assistant_saved');
    },
    /** 首轮默认展开（第 0 条时间线），其余折叠。 */
    isOpen(idx, ti) { return state.focusIdx === idx || (idx === 0 && ti === 0); },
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
  },
};
