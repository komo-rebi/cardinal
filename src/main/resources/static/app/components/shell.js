/**
 * 主框架组件：侧栏 / 顶栏 / 消息流 / 输入区。
 *
 * UI 结构参考主流 agent 框架（Codex / DeepSeek / LobeChat 一类）的共同骨架：
 *   左：会话导航（日期分组 + 搜索 + 归档）  中：对话流（气泡 + 思考 + 工具卡片 + 统计条）
 * 顶栏：会话标题 + 模型选择 + 会话 ID
 * 底栏：输入框 + Agent 选择 + 工具/参数状态
 */
import { ref, computed, watch, nextTick } from '../vue.js';
import { state, activeParams, currentAgent, enabledToolCount, filteredSessions, turnsOf,
         send, newSession, openSession, archiveSession, restoreSession,
         switchAgent, toggleSidebar } from '../store.js';
import { dateGroup } from '../utils.js';

// ---------------- 侧栏：会话导航 ----------------
export const Sidebar = {
  template: `
    <aside class="sidebar" :class="{ collapsed: !state.sidebarOpen }">
      <div class="sb-head">
        <button class="btn-new" @click="onNew">
          <span class="ico">＋</span><span class="lbl">新对话</span>
        </button>
        <div class="sb-search">
          <n-input v-model:value="state.search" size="small" placeholder="搜索会话" clearable
                    @keydown.esc="state.search = ''">
            <template #prefix><span class="ico-s">⌕</span></template>
          </n-input>
        </div>
      </div>

      <div class="sb-list">
        <template v-if="!state.sessions.length && !state.search">
          <div class="sb-empty">还没有历史会话<br>发第一条消息吧</div>
        </template>
        <template v-if="!filteredSessions.length && state.search">
          <div class="sb-empty">没有匹配「{{ state.search }}」的会话</div>
        </template>

        <template v-for="g in groups" :key="g.name">
          <div v-if="g.items.length" class="sb-group">
            <div class="sb-group-title">{{ g.name }}</div>
            <div v-for="s in g.items" :key="s.id"
                 class="sess-item" :class="{ active: s.id === state.currentSessionId }"
                 @click="openSession(s.id)">
              <div class="sess-title">{{ s.title || '(无标题)' }}</div>
              <div class="sess-meta">{{ s.messageCount }} 条</div>
              <button class="sess-act" title="归档" @click.stop="archiveSession(s.id)"><luc-icon name="archive" :size="13"/></button>
            </div>
          </div>
        </template>

        <div v-if="state.archived.length" class="sb-group">
          <div class="sb-group-title arch-toggle" @click="archOpen = !archOpen">
            <luc-icon name="archive" :size="13"/> 已归档 <span class="dim">({{ state.archived.length }})</span>
          </div>
          <div v-if="archOpen">
            <div v-for="s in state.archived" :key="s.id" class="sess-item archived" @click="openSession(s.id)">
              <div class="sess-title">{{ s.title || '(无标题)' }}</div>
              <div class="sess-meta">{{ s.messageCount }} 条</div>
              <button class="sess-act" title="恢复" @click.stop="restoreSession(s.id)"><luc-icon name="undo-2" :size="13"/></button>
            </div>
          </div>
        </div>
      </div>

      <div class="sb-foot">
        <button class="sb-link" :class="{ active: state.view === 'agents' }" @click="state.view = 'agents'">
          <span class="ico"><luc-icon name="bot" :size="15"/></span><span class="lbl">{{ agentLabel }}</span>
          <span class="chip">{{ state.agents.length }}</span>
        </button>
        <button class="sb-link" :class="{ active: state.view === 'tools' }" @click="state.view = 'tools'">
          <span class="ico"><luc-icon name="wrench" :size="15"/></span><span class="lbl">工具</span>
          <span class="chip">{{ enabledToolCount }}</span>
        </button>
        <button class="sb-link" :class="{ active: state.view === 'settings' }" @click="state.view = 'settings'">
          <span class="ico"><luc-icon name="settings" :size="15"/></span><span class="lbl">模型与参数</span>
          <span class="chip" v-if="activeParams.length">{{ activeParams.length }}</span>
        </button>
        <a class="sb-link" href="/architecture.html" target="_blank" title="数据存储设计（自省实时生成）">
          <span class="ico"><luc-icon name="settings" :size="15"/></span><span class="lbl">架构设计</span>
        </a>
      </div>
    </aside>
  `,
  setup() {
    // 模板里用到的动作必须从这里返回：模板表达式只能访问组件实例属性（模块 import 的函数在模板里不可见）
    return { state, activeParams, currentAgent, enabledToolCount, filteredSessions,
             archOpen: ref(false),
             openSession, archiveSession, restoreSession, toggleSidebar };
  },
  computed: {
    agentLabel() { return currentAgent.value ? currentAgent.value.name : '助手'; },
    groups() {
      const order = ['今天', '昨天', '近 7 天', '更早'];
      const map = new Map();
      filteredSessions.value.forEach((s) => {
        const g = dateGroup(s.updatedAt);
        if (!map.has(g)) map.set(g, []);
        map.get(g).push(s);
      });
      return order.filter((n) => map.has(n)).map((n) => ({ name: n, items: map.get(n) }));
    },
  },
  methods: {
    onNew() { newSession(); },
  },
};

// ---------------- 顶栏 ----------------
export const TopBar = {
  template: `
    <header class="topbar">
      <button class="icon-btn" @click="toggleSidebar()" :title="state.sidebarOpen ? '收起侧栏' : '展开侧栏'"><luc-icon name="menu" :size="17"/></button>
      <div class="tb-title">{{ title }}</div>
      <div class="tb-right">
        <template v-if="isChatView">
          <span class="sid-chip" v-if="state.currentSessionId" title="点击复制会话 ID" @click="copyId">ID {{ state.currentSessionId.slice(0,8) }}…</span>
        </template>
        <n-button v-else size="small" quaternary @click="state.view = 'chat'">← 返回对话</n-button>
      </div>
    </header>
  `,
  setup() {
    // 【旧顶栏模型下拉已删】多渠道后模型选择统一走发送框的「渠道·模型」下拉——
    // 两个选择器并存会互相打架（顶栏写 config.model 显式覆盖，会悄悄盖掉底栏的渠道选择）
    return { state, toggleSidebar };
  },
  computed: {
    title() {
      const view = this.state.view;
      if (view === 'agents') return 'Agent 管理';
      if (view === 'tools') return '工具管理';
      if (view === 'settings') return '模型与参数';
      if (view === 'trace') return '调用链';
      if (!state.currentSessionId) return '新对话';
      const first = state.messages.find((m) => m.role === 'user');
      return first ? String(first.content).slice(0, 30) : '新对话';
    },
    isChatView() {
      return this.state.view === 'chat' || this.state.view === 'trace';
    },
  },
  methods: {
    async copyId() {
      try {
        await navigator.clipboard.writeText(state.currentSessionId);
      } catch { /* 剪贴板不可用时忽略 */ }
    },
  },
};

// ---------------- 消息流 ----------------
export const MessageFlow = {
  template: `
    <div class="flow">
      <div v-if="!state.messages.length" class="empty-state">
        <div class="es-intro">
          <div class="es-logo"><luc-icon name="sparkles" :size="26"/></div>
          <h2>开始一段新的对话</h2>
          <p>我能算数、能查资料、能调用你自己的 HTTP 服务。<br>工具在「工具」页注册，人设在「Agent」页定义。</p>
          <div class="es-chips">
            <n-button v-for="s in samples" :key="s" size="small" quaternary @click="ask(s)">{{ s }}</n-button>
          </div>
        </div>
      </div>

      <!-- 按轮次渲染：一轮 = 用户提问 + 段序列（思考→工具→结果→…）+ 最终回答，时间序连贯 -->
      <div v-for="(turn, ti) in turns" :key="ti" class="msg-wrap">
        <div class="msg user">
          <div class="bubble">{{ turn.user.content }}</div>
          <div class="msg-time">{{ turn.user.createdAt }}</div>
        </div>

        <div class="msg ai" :class="{ error: turn.final && turn.final.error }">
          <!-- 行动段：该跳思考（若有）→ 工具点单与结果，按发生顺序；每工具一行摘要，点击展开详情 -->
          <template v-for="(seg, si) in turn.segments" :key="si">
            <details v-if="seg.reasoning && seg.reasoning.trim()" class="think" open>
              <summary><span class="dot"></span>思考过程 · {{ seg.reasoning.length }} 字</summary>
              <div class="think-body md" v-md="seg.reasoning"></div>
            </details>
            <details v-for="(it, ii) in seg.items" :key="ii" class="tool-line">
              <summary>
                <luc-icon name="wrench" :size="12"/>
                <span class="tool-line-name">{{ it.name }}</span>
                <code class="tool-line-args">{{ oneLine(pretty(it.argsJson)) }}</code>
                <span class="tool-line-arrow">→</span>
                <span class="tool-line-result" v-if="it.result != null">{{ oneLine(String(it.result)) }}</span>
                <span class="tool-line-result pending-hint" v-else>执行中…</span>
              </summary>
              <div class="tool-line-detail">
                <div class="tool-label">入参（模型点单原文）</div>
                <pre class="tool-args">{{ pretty(it.argsJson) }}</pre>
                <template v-if="it.result != null">
                  <div class="tool-label">执行结果（回填给模型）</div>
                  <div class="tool-result">{{ it.result }}</div>
                </template>
              </div>
            </details>
          </template>

          <!-- 最终段：该跳思考 → 正文（思考字段优先取 timeline 兑底的 finalReasoning） -->
          <template v-if="turn.final">
            <details v-if="finalReasoning(turn)" class="think" open>
              <summary><span class="dot"></span>思考过程 · {{ finalReasoning(turn).length }} 字</summary>
              <div class="think-body md" v-md="finalReasoning(turn)"></div>
            </details>
            <div v-if="turn.final.pending" class="pending"><n-spin size="small" />{{ turn.final.progress || '思考中…' }}</div>
            <!-- 流式分段：已完成跳（思考段+工具行，结构对齐回放渲染）→ 当前跳缓冲（思考流式 → 正文打字机） -->
            <template v-if="turn.final.pending">
              <template v-for="(seg, si) in (turn.final.segments || [])" :key="'fs' + si">
                <details v-if="seg.reasoning" class="think" open>
                  <summary><span class="dot"></span>思考 · {{ seg.reasoning.length }} 字</summary>
                  <div class="think-body md" v-text="seg.reasoning"></div>
                </details>
                <div v-if="seg.streamContent" class="stream-note" v-text="seg.streamContent"></div>
                <div v-for="(it, ii) in seg.items" :key="'fi' + ii" class="stream-tool">
                  <luc-icon name="wrench" :size="12" />
                  <span class="tool-line-name">{{ it.name }}</span>
                  <code class="tool-line-args" v-if="it.argsJson">{{ oneLine(pretty(it.argsJson)) }}</code>
                  <span class="stream-tool-state" :class="it.state">{{ it.state === 'running' ? '执行中…' : it.state === 'failed' ? '失败' : '完成' }}</span>
                  <span v-if="it.result" class="tool-line-result">{{ oneLine(String(it.result)) }}</span>
                </div>
              </template>
              <details v-if="turn.final.curReasoning" class="think" open>
                <summary><span class="dot"></span>思考中 · {{ turn.final.curReasoning.length }} 字</summary>
                <div class="think-body md" v-text="turn.final.curReasoning"></div>
              </details>
              <div v-if="turn.final.curContent" class="ai-content streaming" v-text="turn.final.curContent"></div>
            </template>
            <div v-if="!turn.final.pending" class="ai-content md" v-md="turn.final.content"></div>
            <div v-if="!turn.final.pending && !turn.final.error && statsOf(turn.final).length" class="statbar">
              <span v-for="s in statsOf(turn.final)" :key="s.label" class="stat" :class="{ warn: s.warn }" :title="s.title">
                {{ s.label }} <b>{{ s.value }}</b>
              </span>
              <a v-if="turn.final.trace" class="detail-link" @click="goTrace(turn.final)"><luc-icon name="search" :size="12"/> 调用链</a>
            </div>
            <div v-if="turn.final.error" class="msg-time">{{ turn.final.createdAt }}</div>
          </template>
        </div>
      </div>
      <!-- 流式自动滚动锚点：始终在消息流末尾 -->
      <div ref="flowTail"></div>
    </div>
  `,
  setup() {
    // 流式自动滚动：进度/思考/正文/分段一变 + 完成回填瞬间，都把滚动容器拉到底（输出到哪行跟到哪行）
    const flowTail = ref(null);
    const tailSig = () => {
      const last = state.messages[state.messages.length - 1];
      if (!last || !last.pending) return 'done';
      return 'live|' + [last.progress || '', (last.curReasoning || '').length,
        (last.curContent || '').length, (last.segments || []).length].join('|');
    };
    watch(tailSig, (nv, ov) => {
      if (nv === ov) return;
      nextTick(() => {
        const el = flowTail.value;
        if (!el) return;
        let sc = el.parentElement;
        while (sc && sc !== document.body) {
          const style = getComputedStyle(sc);
          if (style.overflowY === 'auto' || style.overflowY === 'scroll') { sc.scrollTop = sc.scrollHeight; return; }
          sc = sc.parentElement;
        }
        el.scrollIntoView({ block: 'end' }); // 兑底：页面级滚动场景
      });
    });
    return { state, flowTail,
      samples: ['帮我计算 12*(3+4) 再除以 2', '你有哪些工具可用？', '用一句话介绍你自己'] };
  },
  computed: {
    /** 轮次序列（user + 段序列 + 最终行），见 store.turnsOf。 */
    turns() {
      return turnsOf(state.messages);
    },
  },
  methods: {
    pretty(raw) {
      if (!raw) return '';
      try { return JSON.stringify(JSON.parse(raw), null, 2); } catch { return raw; }
    },
    /** 最终跳思考：消息字段优先，缺了用 timeline 兑底的 turn.finalReasoning。 */
    finalReasoning(turn) {
      const m = turn.final || {};
      return (m.reasoningContent && m.reasoningContent.trim()) ? m.reasoningContent : turn.finalReasoning;
    },
    /** 存根段的工具名列表（一跳可并行点多工具）。 */
    itemsLabel(seg) {
      return (seg.items || []).map((x) => x.name).join(' · ');
    },
    /** 段内第一个已回填的结果（summary 行预览）。 */
    firstResult(seg) {
      const it = (seg.items || []).find((x) => x.result != null);
      return it ? it.result : '';
    },
    /** 结果摘要（summary 行的 → 预览）：过长截断、换行压平。 */
    brief(result) {
      const one = String(result || '').replace(/\s+/g, ' ').trim();
      return one.length > 40 ? one.slice(0, 40) + '…' : one;
    },
    /** 工具行内联摘要：换行压平 + 截断（参数/结果单行展示用）。 */
    oneLine(text) {
      const one = String(text || '').replace(/\s+/g, ' ').trim();
      return one.length > 70 ? one.slice(0, 70) + '…' : one;
    },
    statsOf(m) {
      const out = [];
      const u = m.usage || {};
      const t = m.trace || {};
      const model = m.servedModel || m.requestedModel;
      if (model) out.push({ label: '模型', value: model });
      if (t.elapsedMillis != null) out.push({ label: '耗时', value: (t.elapsedMillis / 1000).toFixed(2) + 's' });
      if (u.totalTokens != null) out.push({ label: 'tokens', value: `${u.promptTokens} + ${u.completionTokens} = ${u.totalTokens}` });
      if (u.reasoningTokens != null) out.push({ label: '思考', value: u.reasoningTokens + ' tok' });
      if (m.finishReason) out.push({ label: 'finish', value: m.finishReason, warn: m.finishReason === 'length' });
      return out;
    },
    goTrace(finalRow) {
      state.view = 'trace';
      // trace 视图的节点序列来自 state.messages 过滤排序，这里传回原行下标用于定位
      state.focusIdx = state.messages.indexOf(finalRow);
    },
    ask(s) { window.dispatchEvent(new CustomEvent('ask', { detail: s })); },
  },
};

// ---------------- 输入区 ----------------
export const Composer = {
  template: `
    <div class="composer">
      <div class="composer-inner">
        <n-input ref="ta" v-model:value="text" type="textarea" :autosize="{ minRows: 1, maxRows: 8 }"
                  placeholder="输入问题，Enter 发送 / Shift+Enter 换行"
                  @keydown.enter.exact.prevent="submit" />
        <n-button type="primary" circle size="large" class="send-btn"
                  :disabled="!text.trim() || state.sending" @click="submit">
          <template #icon>
            <svg viewBox="0 0 24 24" width="17" height="17" fill="none" stroke="currentColor" stroke-width="2.2" stroke-linecap="round" stroke-linejoin="round">
              <path d="m5 12 7-7 7 7"></path><path d="M12 19V5"></path>
            </svg>
          </template>
        </n-button>
      </div>
      <div class="composer-foot">
        <div class="cf-left">
          <div class="agent-pick" v-if="state.agents.length && !state.currentSessionId">
            <span class="ico"><luc-icon name="bot" :size="15"/></span>
            <n-select :value="agentSel" :options="agentOptions" size="small" :consistent-menu-width="false"
                      @update:value="onAgent" />
          </div>
          <div class="agent-pick" v-if="state.channels.length">
            <span class="ico"><luc-icon name="sparkles" :size="15"/></span>
            <n-select :value="channelSel" :options="channelOptions" size="small" :consistent-menu-width="false"
                      @update:value="onChannel" />
          </div>
          <span class="cf-chip" v-if="enabledToolCount || activeParams.length">
            <luc-icon name="wrench" :size="12"/> {{ enabledToolCount }} 工具<template v-if="activeParams.length"> · {{ activeParams.length }} 参数覆盖</template>
          </span>
        </div>
        <div class="cf-right dim" v-if="state.currentSessionId">会话 {{ state.currentSessionId.slice(0,8) }}</div>
      </div>
    </div>
  `,
  setup() {
    const text = ref('');
    return { state, text, enabledToolCount, activeParams };
  },
  computed: {
    agentSel() {
      return state.newAgentId || 'default';
    },
    agentOptions() {
      return state.agents.map((a) => ({ label: a.name, value: a.id }));
    },
    /** 渠道·模型选择器的当前值（"channelId|model"；都空 = 默认渠道默认模型）。 */
    channelSel() {
      return (state.selectedChannelId || '') + '|' + (state.selectedModel || '');
    },
    /** 渠道·模型分组下拉：顶部的"默认渠道"项 + 每渠道一组模型。 */
    channelOptions() {
      const opts = [{ label: '默认渠道', value: '|' }];
      state.channels.forEach((c) => {
        opts.push({
          type: 'group',
          label: c.name + (c.defaultChannel ? ' ★' : ''),
          key: c.id,
          children: c.models.map((m) => ({ label: m, value: c.id + '|' + m })),
        });
      });
      return opts;
    },
  },
  mounted() {
    window.addEventListener('ask', (e) => {
      this.text = e.detail;
      this.$nextTick(() => this.submit());
    });
  },
  methods: {
    async onAgent(id) {
      // 仅新会话可选 agent（创建时定型）；有会话时下拉不渲染，这里只写 newAgentId
      await switchAgent(id);
    },
    onChannel(v) {
      // "channelId|model" → 拆开存；每次请求级生效，随时可切
      const idx = v.indexOf('|');
      state.selectedChannelId = v.slice(0, idx);
      state.selectedModel = v.slice(idx + 1);
    },
    async submit() {
      const t = this.text;
      this.text = '';
      await send(t);
    },
  },
};
