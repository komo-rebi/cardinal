/**
 * 调用链视图（trace）：会话消息流按时间正序平铺成一条链。
 *
 * 结构（沿用旧版已被验证的表达）：
 * - 顶部统计条：提问次数 / 调用次数 / 总耗时 / 总 tokens
 * - 每次调用在回复行上方插一个「调用 #N」提示行，展开看 当次 system / 请求原文 / 响应原文
 * - event 行（切换 Agent 等留痕）也进链路：system 为什么变，时间线上要有因果
 */
import { ref, computed, watch, nextTick } from '../vue.js';
import { state, normalizeCall, callSystem } from '../store.js';
import { prettyJson, copyText } from '../utils.js';

export const TraceView = {
  template: `
    <div class="trace-view">
      <div v-if="!state.messages.length" class="detail-empty">
        还没有对话 —— 发送第一条消息后，这里会出现从开始到结束的完整调用链
      </div>

      <template v-else>
        <div class="trace-stats">
          <span class="tl-chip">提问 {{ userCount }} 次</span>
          <span class="tl-chip">调用 {{ calls.length }} 次</span>
          <span class="tl-chip">上游总耗时 {{ (totalMs/1000).toFixed(2) }}s</span>
          <span class="tl-chip" v-if="totalTok">总 tokens {{ totalTok }}</span>
        </div>

        <div class="trace-list">
          <template v-for="(m, idx) in state.messages" :key="idx">
            <!-- 调用提示行（assistant 回复之前） -->
            <details v-if="m.role === 'assistant'" class="trace-call"
                     :data-call-idx="idx" :open="focusIdx === idx" :ref="el => registerCall(idx, el)">
              <summary>
                <span class="role-badge call">调用 #{{ callNo(idx) }}</span>
                <span class="sum">请求 / 响应原文</span>
                <span class="tl-chip sys" :class="{ changed: isChanged(idx) }" v-if="sysOf(idx)"
                      :title="sysOf(idx)">system: {{ brief(sysOf(idx)) }}</span>
                <span class="tl-chip" v-if="httpOf(idx)">HTTP {{ httpOf(idx) }}</span>
                <span class="tl-chip" v-if="elapsedOf(idx) != null">上游 {{ (elapsedOf(idx)/1000).toFixed(2) }}s</span>
                <span class="tl-chip" v-if="tokOf(idx) != null">{{ tokOf(idx) }} tok</span>
                <span class="tl-time">{{ timeOf(idx) }}</span>
              </summary>
              <div class="call-body">
                <div class="raw-block">
                  <div class="raw-head">当次 system（从请求原文解析）</div>
                  <pre>{{ sysOf(idx) || '（该次调用未携带 system）' }}</pre>
                </div>
                <div class="raw-block">
                  <div class="raw-head">请求原文（requestBody）
                    <button class="copy-btn" @click.prevent="copyRaw(idx, 'requestBody')">复制</button>
                  </div>
                  <pre>{{ rawOf(idx, 'requestBody') }}</pre>
                </div>
                <div class="raw-block">
                  <div class="raw-head">响应原文（responseBody）
                    <button class="copy-btn" @click.prevent="copyRaw(idx, 'responseBody')">复制</button>
                  </div>
                  <pre>{{ rawOf(idx, 'responseBody') }}</pre>
                </div>
              </div>
            </details>

            <!-- 消息行 -->
            <div class="trace-line" :class="[m.role, { flash: focusIdx === idx }]">
              <span class="role-badge" :class="m.role">{{ m.role }}</span>
              <span class="content">{{ m.content }}</span>
              <span class="tl-time">{{ m.createdAt || '' }}</span>
            </div>
          </template>
        </div>
      </template>
    </div>
  `,
  setup() {
    const callEls = new Map();
    const focusIdx = computed(() => state.focusIdx);
    return { state, focusIdx, callEls, registerCall };
    function registerCall(idx, el) {
      if (el) callEls.set(idx, el); else callEls.delete(idx);
    }
  },
  computed: {
    calls() { return state.messages.filter((m) => m.role === 'assistant'); },
    userCount() { return state.messages.filter((m) => m.role === 'user').length; },
    totalMs() { return this.calls.reduce((s, m) => s + ((m.trace && m.trace.elapsedMillis) || 0), 0); },
    totalTok() { return this.calls.reduce((s, m) => s + ((m.usage && m.usage.totalTokens) || 0), 0); },
  },
  watch: {
    // 定位：从气泡「调用链」跳过来时滚动到对应节点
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
    callNo(idx) {
      // 第几次调用：按 assistant 出现顺序编号
      let n = 0;
      for (let i = 0; i <= idx; i++) if (state.messages[i].role === 'assistant') n++;
      return n;
    },
    sysOf(idx) { return callSystem(state.messages[idx]); },
    isChanged(idx) {
      // 与上一次调用的 system 不同 → 标黄（换 agent / 覆盖人设的因果可视化）
      let prev = null;
      for (let i = 0; i < idx; i++) {
        if (state.messages[i].role === 'assistant') {
          const s = callSystem(state.messages[i]);
          if (s != null) prev = s;
        }
      }
      const cur = this.sysOf(idx);
      return prev != null && cur != null && prev !== cur;
    },
    brief(s) { return s.length > 24 ? s.slice(0, 24) + '…' : s; },
    httpOf(idx) { const t = state.messages[idx].trace; return t ? t.httpStatus : null; },
    elapsedOf(idx) { return normalizeCall(state.messages[idx]).elapsed; },
    tokOf(idx) { const u = state.messages[idx].usage; return u ? u.totalTokens : null; },
    timeOf(idx) { return normalizeCall(state.messages[idx]).requestTime || '—'; },
    rawOf(idx, key) {
      const t = state.messages[idx].trace;
      if (!t || !t[key]) return '无数据';
      return prettyJson(t[key]);
    },
    async copyRaw(idx, key) {
      const t = state.messages[idx].trace;
      if (!t || !t[key]) return;
      await copyText(t[key]);
    },
  },
};
