/**
 * 右侧抽屉：Agent 管理 / 工具管理 / 模型参数。
 *
 * 为什么用右侧抽屉而不是居中弹窗：主流 agent 框架（Cursor / Codex / DeepSeek）都把
 * 设置类面板做成侧滑抽屉——不遮挡对话流，改完即关、上下文不丢。
 */
import { ref, computed } from '../vue.js';
import { state, loadAgents, loadTools, saveConfig, resetConfig, notify, PARAM_ID_LIST, NUMERIC_PARAMS } from '../store.js';
import { api } from '../api.js';

// ---------------- 抽屉外壳 ----------------
export const Drawer = {
  template: `
    <transition name="drawer">
      <div v-if="state.panel" class="drawer-wrap" @click.self="close">
        <aside class="drawer">
          <header class="dw-head">
            <b>{{ title }}</b>
            <button class="icon-btn" @click="close">✕</button>
          </header>
          <div class="dw-body">
            <AgentPanel v-if="state.panel === 'agents'" />
            <ToolPanel v-else-if="state.panel === 'tools'" />
            <SettingsPanel v-else-if="state.panel === 'settings'" />
          </div>
        </aside>
      </div>
    </transition>
  `,
  setup() {
    return { state };
  },
  computed: {
    title() {
      return { agents: '🤖 Agent 管理', tools: '🧰 工具管理', settings: '⚙️ 模型与参数' }[this.state.panel] || '';
    },
  },
  methods: {
    close() { this.state.panel = null; },
  },
};

// ---------------- Agent 管理 ----------------
export const AgentPanel = {
  template: `
    <div class="panel">
      <div class="p-hint">Agent = 一套人设（system prompt）。会话绑定 Agent 后每轮请求自动携带；改选即切换，下一轮生效，历史不动。</div>

      <div class="p-list">
        <div v-for="a in state.agents" :key="a.id" class="p-card" :class="{ editing: editingId === a.id }">
          <div class="p-card-main">
            <div class="p-title">
              {{ a.name }}
              <span class="tl-chip" v-if="a.builtin">内置</span>
              <span class="tl-chip">{{ a.sessionCount }} 会话</span>
            </div>
            <div class="p-sub">{{ (a.systemPrompt || '').slice(0, 70) }}{{ (a.systemPrompt||'').length > 70 ? '…' : '' }}</div>
          </div>
          <div class="p-ops">
            <button class="btn-mini" @click="edit(a)">编辑</button>
            <button v-if="!a.builtin" class="btn-mini danger" @click="del(a)">删除</button>
          </div>
        </div>
        <div v-if="!state.agents.length" class="p-empty">加载中…</div>
      </div>

      <div class="p-edit-hint" v-if="editingId">正在编辑：{{ editingName }}
        <button class="btn-mini" @click="reset">取消</button>
      </div>

      <div class="grid">
        <div class="field full">
          <label><b>名称</b></label>
          <input v-model="form.name" placeholder="如 海盗助手">
        </div>
        <div class="field full">
          <label><b>系统提示词（system prompt）</b></label>
          <textarea v-model="form.systemPrompt" placeholder="该 agent 的人设；会话绑定它之后每轮请求自动携带"></textarea>
        </div>
      </div>
      <div class="p-actions">
        <button class="btn primary" @click="save">{{ editingId ? '保存修改' : '创建 Agent' }}</button>
      </div>
    </div>
  `,
  setup() {
    const editingId = ref(null);
    const editingName = ref('');
    const form = ref({ name: '', systemPrompt: '' });
    return { state, editingId, editingName, form };
  },
  methods: {
    edit(a) {
      this.editingId = a.id;
      this.editingName = a.name;
      this.form = { name: a.name, systemPrompt: a.systemPrompt };
    },
    reset() {
      this.editingId = null;
      this.form = { name: '', systemPrompt: '' };
    },
    async del(a) {
      if (!confirm('删除该 Agent？被会话引用的会被服务端拒绝。')) return;
      try {
        await api.deleteAgent(a.id);
        await loadAgents();
        notify('已删除', 'ok');
      } catch (err) {
        notify('删除失败：' + err.message, 'error');
      }
    },
    async save() {
      const name = (this.form.name || '').trim();
      const systemPrompt = (this.form.systemPrompt || '').trim();
      if (!name || !systemPrompt) { notify('名称与系统提示词都不能为空', 'error'); return; }
      try {
        if (this.editingId) await api.updateAgent(this.editingId, { name, systemPrompt });
        else await api.createAgent({ name, systemPrompt });
        this.reset();
        await loadAgents();
        notify('已保存', 'ok');
      } catch (err) {
        notify('保存失败：' + err.message, 'error');
      }
    },
  },
};

// ---------------- 工具管理 ----------------
const SCHEMA_TEMPLATE = JSON.stringify(
  { type: 'object', properties: { query: { type: 'string', description: '查询内容' } }, required: ['query'] }, null, 2);

export const ToolPanel = {
  template: `
    <div class="panel">
      <div class="p-hint">
        <b>系统工具</b>：应用内置（如计算器），说明书以代码为准，只能启停。<br>
        <b>自定义工具</b>：HTTP 工具——模型点单的参数 JSON 会 POST 到你填的 URL，响应文本回填给模型。
      </div>

      <div class="p-list">
        <div v-for="t in state.tools" :key="t.id" class="p-card" :class="{ off: !t.enabled }">
          <div class="p-card-main">
            <div class="p-title">
              {{ t.name }}
              <span class="tl-chip" :class="t.builtin ? 'sys' : 'custom'">{{ t.builtin ? '系统' : '自定义' }}</span>
              <span class="tl-chip bad" v-if="!schemaOk(t)">参数定义非法（已被跳过）</span>
            </div>
            <div class="p-sub">{{ (t.description || '').slice(0, 70) }}{{ (t.description||'').length > 70 ? '…' : '' }}</div>
            <div class="p-url" v-if="!t.builtin && t.http">{{ t.http.url }}</div>
          </div>
          <div class="p-ops">
            <label class="switch" :title="t.enabled ? '停用后不再随请求发给模型' : '启用'">
              <input type="checkbox" :checked="t.enabled" @change="toggle(t, $event.target.checked)">
              <span class="track"></span>
            </label>
            <button v-if="!t.builtin" class="btn-mini" @click="edit(t)">编辑</button>
            <button v-if="!t.builtin" class="btn-mini danger" @click="del(t)">删除</button>
          </div>
        </div>
        <div v-if="!state.tools.length" class="p-empty">还没有工具</div>
      </div>

      <div class="p-edit-hint" v-if="editingId">正在编辑：{{ editingName }}
        <button class="btn-mini" @click="reset">取消</button>
      </div>

      <div class="grid">
        <div class="field full">
          <label><b>名称（function.name，字母/数字/_/-）</b></label>
          <input v-model="form.name" placeholder="如 weather_query">
        </div>
        <div class="field full">
          <label><b>描述（模型据此决定用不用、怎么用——写得越准点单越准）</b></label>
          <textarea v-model="form.description" placeholder="干什么用、什么时候该用"></textarea>
        </div>
        <div class="field full">
          <label><b>URL（模型点单的参数 JSON 会 POST 到这里）</b></label>
          <input v-model="form.url" placeholder="https://your-service.example/api/weather">
        </div>
        <div class="field full">
          <label><b>请求头（可选 JSON 对象，如 {"Authorization":"Bearer xxx"}）</b></label>
          <textarea v-model="form.headers" rows="2">{}</textarea>
        </div>
        <div class="field full">
          <label><b>参数 Schema（JSON Schema，模型的参数说明书）</b></label>
          <textarea v-model="form.schema" rows="8"></textarea>
        </div>
      </div>
      <div class="p-actions">
        <button class="btn primary" @click="save">{{ editingId ? '保存修改' : '创建自定义工具' }}</button>
      </div>
    </div>
  `,
  setup() {
    const editingId = ref(null);
    const editingName = ref('');
    const form = ref({ name: '', description: '', url: '', headers: '{}', schema: SCHEMA_TEMPLATE });
    return { state, editingId, editingName, form };
  },
  methods: {
    schemaOk(t) {
      // parameters 必须是 JSON 对象；非对象（如字符串）会被上游拒整单，界面标出来
      return !!t.schema && typeof t.schema === 'object' && !Array.isArray(t.schema);
    },
    edit(t) {
      this.editingId = t.id;
      this.editingName = t.name;
      this.form = {
        name: t.name,
        description: t.description || '',
        url: (t.http && t.http.url) || '',
        headers: (t.http && t.http.headers) ? JSON.stringify(t.http.headers, null, 2) : '{}',
        schema: t.schema ? JSON.stringify(t.schema, null, 2) : SCHEMA_TEMPLATE,
      };
    },
    reset() {
      this.editingId = null;
      this.form = { name: '', description: '', url: '', headers: '{}', schema: SCHEMA_TEMPLATE };
    },
    async toggle(t, enabled) {
      try {
        await api.setToolEnabled(t.id, enabled);
        await loadTools();
      } catch (err) {
        notify('操作失败：' + err.message, 'error');
        await loadTools(); // 失败回滚 UI 状态
      }
    },
    async del(t) {
      if (!confirm('删除该自定义工具？')) return;
      try {
        await api.deleteTool(t.id);
        await loadTools();
        notify('已删除', 'ok');
      } catch (err) {
        notify('删除失败：' + err.message, 'error');
      }
    },
    async save() {
      const name = (this.form.name || '').trim();
      const description = (this.form.description || '').trim();
      const url = (this.form.url || '').trim();
      let headers = {}, schema = null;
      try { headers = JSON.parse(this.form.headers || '{}'); } catch { notify('请求头不是合法 JSON', 'error'); return; }
      try { schema = JSON.parse(this.form.schema); } catch { notify('参数 Schema 不是合法 JSON', 'error'); return; }
      const body = { name, description, schema, http: { url, headers } };
      try {
        if (this.editingId) await api.updateTool(this.editingId, body);
        else await api.createTool(body);
        this.reset();
        await loadTools();
        notify('已保存', 'ok');
      } catch (err) {
        notify('保存失败：' + err.message, 'error');
      }
    },
  },
};

// ---------------- 模型与参数 ----------------
export const SettingsPanel = {
  template: `
    <div class="panel">
      <div class="p-hint">留空 = 该字段不发送（由上游取默认值）。参数保存在浏览器 localStorage，仅本机生效。</div>
      <div class="grid">
        <div class="field full">
          <label><b>新会话 Agent</b>（只决定新对话用哪个）</label>
          <select v-model="state.newAgentId">
            <option v-for="a in state.agents" :key="a.id" :value="a.id">{{ a.name }}{{ a.builtin ? '（内置）' : '' }}</option>
          </select>
        </div>
        <div class="field full">
          <label><b>system</b>（人设提示词，仅作会话级覆盖：留空=用 Agent 模板）</label>
          <textarea v-model="form.system" rows="3" placeholder="留空=用所选 Agent 的模板"></textarea>
        </div>
        <div class="field full">
          <label><b>model</b>（留空=服务端配置）</label>
          <input v-model="form.model" placeholder="如 glm-5-3-flash-260828">
        </div>
        <div class="field"><label><b>temperature</b> 0~2</label><input type="number" step="0.1" v-model="form.temperature" placeholder="默认 1"></div>
        <div class="field"><label><b>top_p</b> 0~1</label><input type="number" step="0.05" v-model="form.top_p" placeholder="默认 1"></div>
        <div class="field"><label><b>max_tokens</b></label><input type="number" step="1" v-model="form.max_tokens" placeholder="默认=模型上限"></div>
        <div class="field"><label><b>n</b> 候选数</label><input type="number" step="1" v-model="form.n" placeholder="默认 1"></div>
        <div class="field"><label><b>presence_penalty</b> -2~2</label><input type="number" step="0.1" v-model="form.presence_penalty" placeholder="默认 0"></div>
        <div class="field"><label><b>frequency_penalty</b> -2~2</label><input type="number" step="0.1" v-model="form.frequency_penalty" placeholder="默认 0"></div>
        <div class="field"><label><b>seed</b> 近似确定性</label><input type="number" step="1" v-model="form.seed" placeholder="不传"></div>
        <div class="field"><label><b>stop</b> 逗号分隔</label><input v-model="form.stop" placeholder="如 。,###"></div>
      </div>
      <div class="p-actions">
        <button class="btn" @click="clear">全部清空</button>
        <button class="btn primary" @click="apply">应用到后续请求</button>
      </div>
    </div>
  `,
  setup() {
    const form = ref({});
    return { state, form, PARAM_ID_LIST };
  },
  mounted() {
    this.sync();
  },
  methods: {
    sync() {
      const f = {};
      PARAM_ID_LIST.forEach((n) => { f[n] = String(state.config[n] ?? ''); });
      this.form = f;
    },
    apply() {
      const patch = {};
      PARAM_ID_LIST.forEach((n) => { patch[n] = (this.form[n] ?? '').trim(); });
      saveConfig(patch);
      notify('已应用到后续请求', 'ok');
    },
    clear() {
      resetConfig();
      this.sync();
      notify('已清空全部参数', 'ok');
    },
  },
};
