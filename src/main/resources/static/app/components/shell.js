/**
 * 主框架组件：侧栏 / 顶栏 / 消息流 / 输入区。
 *
 * UI 结构参考主流 agent 框架（Codex / DeepSeek / LobeChat 一类）的共同骨架：
 *   左：会话导航（日期分组 + 搜索 + 归档）  中：对话流（气泡 + 思考 + 工具卡片 + 统计条）
 * 顶栏：会话标题 + 模型选择 + 会话 ID
 * 底栏：输入框 + Agent 选择 + 工具/参数状态
 */
import { ref, computed, watch } from '../vue.js';
import { state, activeParams, currentAgent, enabledToolCount, filteredSessions,
         send, newSession, openSession, archiveSession, restoreSession,
         switchAgent, toggleSidebar, saveConfig } from '../store.js';
import { dateGroup } from '../utils.js';
import { api } from '../api.js';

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
          <div class="model-pick">
            <span class="ico"><luc-icon name="brain-circuit" :size="15"/></span>
            <n-select v-model:value="modelSel" :options="modelOptions" size="small" :consistent-menu-width="false" />
          </div>
        </template>
        <n-button v-else size="small" quaternary @click="state.view = 'chat'">← 返回对话</n-button>
      </div>
    </header>
  `,
  setup() {
    // 模型清单来自服务端（/api/models）：模型 id 与通道强绑定，前端不能硬编码
    const models = ref([]);
    const defaultModel = ref('');
    const modelSel = ref('');
    api.models().then((d) => {
      models.value = d.models || [];
      defaultModel.value = d.defaultModel || '';
    }).catch(() => {});
    // 下拉改动即写入本地配置（空=用服务端默认）
    watch(modelSel, (v) => saveConfig({ model: v || '' }));
    return { state, toggleSidebar, models, defaultModel, modelSel };
  },
  computed: {
    modelOptions() {
      const opts = [];
      if (this.defaultModel) opts.push({ label: '默认模型（' + this.defaultModel + '）', value: '' });
      else opts.push({ label: '默认模型', value: '' });
      this.models.forEach((m) => opts.push({ label: m, value: m }));
      return opts;
    },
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

      <div v-for="(m, i) in state.messages" :key="i" class="msg-wrap">
        <div v-if="m.role === 'user'" class="msg user">
          <div class="bubble">{{ m.content }}</div>
          <div class="msg-time">{{ m.createdAt }}</div>
        </div>

        <div v-else-if="m.role === 'event'" class="msg-event">
          <span>{{ m.content }}</span><span class="dim"> · {{ m.createdAt }}</span>
        </div>

        <!-- 工具结果行（会话树中间态入库后出现在回放里）：紧凑展示，不走 AI 气泡 -->
        <div v-else-if="m.role === 'tool'" class="msg-event">
          <span class="dim">🔧 回填 {{ m.content }}</span><span class="dim"> · {{ m.createdAt }}</span>
        </div>

        <div v-else class="msg ai" :class="{ error: m.error }">
          <!-- 思考过程：模型的内心戏，折叠在正文之上 -->
          <details v-if="m.reasoningContent && m.reasoningContent.trim()" class="think">
            <summary><span class="dot"></span>思考过程 · {{ m.reasoningContent.length }} 字</summary>
            <div class="think-body md" v-md="m.reasoningContent"></div>
          </details>

          <!-- 工具调用：点单原文 + 执行结果（模型"真的动手了"的证据） -->
          <details v-if="m.toolExecutions && m.toolExecutions.length" class="toolset">
            <summary>
              <span class="dot"></span>调用了 {{ m.toolExecutions.length }} 个工具
              <span class="names">{{ toolNames(m) }}</span>
            </summary>
            <div class="toolset-body">
              <div v-for="(t, ti) in m.toolExecutions" :key="ti" class="tool-item">
                <div class="tool-head"><span class="tool-ico"><luc-icon name="wrench" :size="13"/></span><span class="tool-name">{{ t.toolName }}</span></div>
                <div class="tool-label">入参（模型点单原文）</div>
                <pre class="tool-args">{{ pretty(t.argumentsJson) }}</pre>
                <div class="tool-label">执行结果（回填给模型）</div>
                <div class="tool-result">{{ t.result }}</div>
              </div>
            </div>
          </details>

          <div v-if="m.pending" class="pending"><n-spin size="small" />思考中…</div>
          <div v-else class="ai-content md" v-md="m.content"></div>

          <div v-if="!m.pending && !m.error && statsOf(m).length" class="statbar">
            <span v-for="s in statsOf(m)" :key="s.label" class="stat" :class="{ warn: s.warn }" :title="s.title">
              {{ s.label }} <b>{{ s.value }}</b>
            </span>
            <a v-if="m.trace" class="detail-link" @click="goTrace(i)"><luc-icon name="search" :size="12"/> 调用链</a>
          </div>
          <div v-if="m.error" class="msg-time">{{ m.createdAt }}</div>
        </div>
      </div>
    </div>
  `,
  setup() {
    return { state, samples: ['帮我计算 12*(3+4) 再除以 2', '你有哪些工具可用？', '用一句话介绍你自己'] };
  },
  methods: {
    pretty(raw) {
      if (!raw) return '';
      try { return JSON.stringify(JSON.parse(raw), null, 2); } catch { return raw; }
    },
    toolNames(m) { return m.toolExecutions.map((t) => t.toolName).join(' · '); },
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
    goTrace(i) {
      state.view = 'trace';
      state.focusIdx = i;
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
          <div class="agent-pick" v-if="state.agents.length">
            <span class="ico"><luc-icon name="bot" :size="15"/></span>
            <n-select :value="agentSel" :options="agentOptions" size="small" :consistent-menu-width="false"
                      @update:value="onAgent" />
          </div>
          <span class="cf-chip" v-if="enabledToolCount"><luc-icon name="wrench" :size="12"/> {{ enabledToolCount }} 个工具已启用</span>
          <span class="cf-chip" v-if="activeParams.length"><luc-icon name="settings" :size="12"/> {{ activeParams.length }} 项参数已覆盖</span>
        </div>
        <div class="cf-right dim">{{ state.currentSessionId ? '会话 ' + state.currentSessionId.slice(0,8) : '新会话将自动创建' }}</div>
      </div>
    </div>
  `,
  setup() {
    const text = ref('');
    return { state, text, enabledToolCount, activeParams };
  },
  computed: {
    agentSel() {
      return state.currentSessionId ? (state.currentAgentId || 'default') : state.newAgentId;
    },
    agentOptions() {
      return state.agents.map((a) => ({ label: a.name, value: a.id }));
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
      await switchAgent(id);
      if (!state.currentSessionId) state.newAgentId = id;
    },
    async submit() {
      const t = this.text;
      this.text = '';
      await send(t);
    },
  },
};
