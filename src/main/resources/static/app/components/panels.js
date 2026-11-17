/**
 * 右侧抽屉：Agent 管理 / 工具管理 / 模型参数。
 *
 * 为什么用右侧抽屉而不是居中弹窗：主流 agent 框架（Cursor / Codex / DeepSeek）都把
 * 设置类面板做成侧滑抽屉——不遮挡对话流，改完即关、上下文不丢。
 */
import { ref, computed } from '../vue.js';
import { state, loadAgents, loadTools, saveConfig, resetConfig, notify, PARAM_ID_LIST, NUMERIC_PARAMS } from '../store.js';
import { api } from '../api.js';

// ---------------- Agent 管理（整页） ----------------
export const AgentPanel = {
  template: `
    <div class="page">
      <div class="page-head">
        <h1>Agent</h1>
        <p>Agent = 一套人设（system prompt）。会话绑定 Agent 后每轮请求自动携带；改选即切换，下一轮生效，历史不动。</p>
      </div>

      <div class="page-grid">
        <n-card v-for="a in state.agents" :key="a.id" size="small" hoverable
                 class="p-card" :class="{ editing: editingId === a.id }">
          <template #header>
            <div class="p-title">
              {{ a.name }}
              <n-tag v-if="a.builtin" size="small" :bordered="false" type="info">内置</n-tag>
              <n-tag size="small" :bordered="false">{{ a.sessionCount }} 会话</n-tag>
            </div>
          </template>
          <template #header-extra>
            <n-button size="tiny" quaternary @click="edit(a)">编辑</n-button>
            <n-button v-if="!a.builtin" size="tiny" quaternary type="error" @click="del(a)">删除</n-button>
          </template>
          <div class="p-sub">{{ (a.systemPrompt || '').slice(0, 90) }}{{ (a.systemPrompt||'').length > 90 ? '…' : '' }}</div>
        </n-card>
        <div v-if="!state.agents.length" class="p-empty">加载中…</div>
      </div>

      <div class="page-section">
        <h2>{{ editingId ? '编辑 Agent' : '新建 Agent' }}</h2>
        <div v-if="editingId" class="p-edit-hint">正在编辑：{{ editingName }}
          <n-button size="tiny" quaternary @click="reset">取消编辑</n-button>
        </div>
        <n-form label-placement="top" size="small" :show-feedback="false">
          <n-form-item label="名称">
            <n-input v-model:value="form.name" placeholder="如 海盗助手" />
          </n-form-item>
          <n-form-item label="系统提示词（system prompt）">
            <n-input v-model:value="form.systemPrompt" type="textarea" :rows="4"
                     placeholder="该 agent 的人设；会话绑定它之后每轮请求自动携带" />
          </n-form-item>
        </n-form>
        <div class="p-actions">
          <n-button type="primary" @click="save">{{ editingId ? '保存修改' : '创建 Agent' }}</n-button>
        </div>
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
    <div class="page">
      <div class="page-head">
        <h1>工具</h1>
        <p><b>系统工具</b>：应用内置（如计算器），说明书以代码为准，只能启停。<br>
           <b>自定义工具</b>：HTTP 工具——模型点单的参数 JSON 会 POST 到你填的 URL，响应文本回填给模型。</p>
      </div>

      <div class="page-grid">
        <n-card v-for="t in state.tools" :key="t.id" size="small" hoverable
                 class="p-card" :class="{ off: !t.enabled }">
          <template #header>
            <div class="p-title">
              {{ t.name }}
              <n-tag size="small" :bordered="false" :type="t.builtin ? 'info' : 'success'">{{ t.builtin ? '系统' : '自定义' }}</n-tag>
              <n-tag v-if="!schemaOk(t)" size="small" :bordered="false" type="error">参数定义非法（已被跳过）</n-tag>
            </div>
          </template>
          <template #header-extra>
            <n-tooltip trigger="hover">
              <template #trigger>
                <n-switch :value="t.enabled" size="small" @update:value="toggle(t, $event)" />
              </template>
              {{ t.enabled ? '停用后不再随请求发给模型' : '启用' }}
            </n-tooltip>
            <n-button v-if="!t.builtin" size="tiny" quaternary @click="edit(t)">编辑</n-button>
            <n-button v-if="!t.builtin" size="tiny" quaternary type="error" @click="del(t)">删除</n-button>
          </template>
          <div class="p-sub">{{ (t.description || '').slice(0, 90) }}{{ (t.description||'').length > 90 ? '…' : '' }}</div>
          <div class="p-url" v-if="!t.builtin && t.http">{{ t.http.url }}</div>
        </n-card>
        <div v-if="!state.tools.length" class="p-empty">还没有工具</div>
      </div>

      <div class="page-section">
        <h2>{{ editingId ? '编辑自定义工具' : '新建自定义工具' }}</h2>
        <div v-if="editingId" class="p-edit-hint">正在编辑：{{ editingName }}
          <n-button size="tiny" quaternary @click="reset">取消编辑</n-button>
        </div>
        <n-form label-placement="top" size="small" :show-feedback="false">
          <n-form-item label="名称（function.name，字母/数字/_/-）">
            <n-input v-model:value="form.name" placeholder="如 weather_query" />
          </n-form-item>
          <n-form-item label="描述（模型据此决定用不用、怎么用——写得越准点单越准）">
            <n-input v-model:value="form.description" type="textarea" :rows="2"
                     placeholder="干什么用、什么时候该用" />
          </n-form-item>
          <n-form-item label="URL（模型点单的参数 JSON 会 POST 到这里）">
            <n-input v-model:value="form.url" placeholder="https://your-service.example/api/weather" />
          </n-form-item>
          <n-form-item label="请求头（可选 JSON 对象，如 {&quot;Authorization&quot;:&quot;Bearer xxx&quot;}）">
            <n-input v-model:value="form.headers" type="textarea" :rows="2" placeholder="{}" />
          </n-form-item>
          <n-form-item label="参数 Schema（JSON Schema，模型的参数说明书）">
            <n-input v-model:value="form.schema" type="textarea" :rows="8" />
          </n-form-item>
        </n-form>
        <div class="p-actions">
          <n-button type="primary" @click="save">{{ editingId ? '保存修改' : '创建自定义工具' }}</n-button>
        </div>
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
/** 渠道表单空模板（编辑时被 editChannel 覆盖）。 */
function emptyChannelForm() {
  return { id: null, name: '', baseUrl: '', protocol: 'openai', models: '', apiKey: '', timeoutSeconds: '120' };
}

export const SettingsPanel = {
  template: `
    <div class="page">
      <div class="page-head">
        <h1>模型与参数</h1>
        <p>留空 = 该字段不发送（由上游取默认值）。参数保存在浏览器 localStorage，仅本机生效。</p>
      </div>
      <div class="page-section">
        <h2>LLM 渠道（多模型配置）</h2>
        <p class="dim" style="margin-top:-6px;margin-bottom:12px">端点 + 协议 + key + 模型清单一体管理；key 只存服务端，列表仅显示打码。发送框下拉选「渠道·模型」即可切换，每次请求级生效。</p>
        <div class="ch-list">
          <div v-for="c in state.channels" :key="c.id" class="ch-row">
            <div class="ch-top">
              <span class="ch-name">{{ c.defaultChannel ? '★ ' : '' }}{{ c.name }}</span>
              <span class="ch-sub dim">{{ c.baseUrl }} · {{ c.models.join(', ') }}</span>
              <span class="ch-ops">
                <n-button size="tiny" @click="editChannel(c)">编辑</n-button>
                <n-button size="tiny" @click="setDefaultChannel(c)" :disabled="c.defaultChannel">设默认</n-button>
                <n-button size="tiny" type="error" ghost @click="delChannel(c)" :disabled="c.defaultChannel">删除</n-button>
              </span>
            </div>
          </div>
        </div>
        <n-form label-placement="top" size="small" :show-feedback="false" style="margin-top:14px">
          <div class="grid">
            <n-form-item label="渠道名"><n-input v-model:value="chForm.name" placeholder="如 my-glm-5.3-flash" /></n-form-item>
            <n-form-item label="协议">
              <n-select v-model:value="chForm.protocol" :options="[{label:'openai 兼容',value:'openai'},{label:'anthropic',value:'anthropic'}]" />
            </n-form-item>
          </div>
          <n-form-item label="端点 base-url"><n-input v-model:value="chForm.baseUrl" placeholder="如 https://open.bigmodel.cn/api/coding/paas/v4" /></n-form-item>
          <n-form-item label="模型清单（逗号分隔，第一个为默认）"><n-input v-model:value="chForm.models" placeholder="如 glm-5.3-flash, glm-4.6" /></n-form-item>
          <div class="grid">
            <n-form-item :label="chForm.id ? 'API key（留空 = 保持原值）' : 'API key'">
              <n-input v-model:value="chForm.apiKey" type="password" show-password-on="click" placeholder="sk-..." />
            </n-form-item>
            <n-form-item label="超时秒数"><n-input v-model:value="chForm.timeoutSeconds" type="number" /></n-form-item>
          </div>
        </n-form>
        <div class="p-actions">
          <n-button v-if="chForm.id" @click="resetChannelForm">取消编辑</n-button>
          <n-button type="primary" @click="saveChannel">{{ chForm.id ? '保存修改' : '新增渠道' }}</n-button>
        </div>
      </div>
      <div class="page-section">
        <n-form label-placement="top" size="small" :show-feedback="false">
          <n-form-item label="新会话 Agent（只决定新对话用哪个）">
            <n-select v-model:value="state.newAgentId" :options="agentOptions" />
          </n-form-item>
          <n-form-item label="model（显式覆盖：留空=用发送框下拉的渠道·模型）">
            <n-input v-model:value="form.model" placeholder="留空 = 用发送框下拉的选择" />
          </n-form-item>
          <div class="grid">
            <n-form-item label="temperature 0~2"><n-input v-model:value="form.temperature" type="number" placeholder="默认 1" /></n-form-item>
            <n-form-item label="top_p 0~1"><n-input v-model:value="form.top_p" type="number" placeholder="默认 1" /></n-form-item>
            <n-form-item label="max_tokens"><n-input v-model:value="form.max_tokens" type="number" placeholder="默认=模型上限" /></n-form-item>
            <n-form-item label="n 候选数"><n-input v-model:value="form.n" type="number" placeholder="默认 1" /></n-form-item>
            <n-form-item label="presence_penalty -2~2"><n-input v-model:value="form.presence_penalty" type="number" placeholder="默认 0" /></n-form-item>
            <n-form-item label="frequency_penalty -2~2"><n-input v-model:value="form.frequency_penalty" type="number" placeholder="默认 0" /></n-form-item>
            <n-form-item label="seed 近似确定性"><n-input v-model:value="form.seed" type="number" placeholder="不传" /></n-form-item>
            <n-form-item label="stop 逗号分隔"><n-input v-model:value="form.stop" placeholder="如 。,###" /></n-form-item>
          </div>
        </n-form>
        <div class="p-actions">
          <n-button @click="clear">全部清空</n-button>
          <n-button type="primary" @click="apply">应用到后续请求</n-button>
        </div>
      </div>
    </div>
  `,
  setup() {
    const form = ref({});
    const chForm = ref(emptyChannelForm());
    return { state, form, chForm, PARAM_ID_LIST };
  },
  computed: {
    agentOptions() {
      return state.agents.map((a) => ({ label: a.name + (a.builtin ? '（内置）' : ''), value: a.id }));
    },
  },
  mounted() {
    this.sync();
    loadChannels();
  },
  methods: {
    /** 渠道表单：预填编辑对象（key 不回填，留空 = 保持原值）。 */
    editChannel(c) {
      this.chForm = {
        id: c.id, name: c.name, baseUrl: c.baseUrl, protocol: c.protocol,
        models: c.models.join(', '), apiKey: '', timeoutSeconds: String(c.timeoutSeconds),
      };
    },
    resetChannelForm() {
      this.chForm = emptyChannelForm();
    },
    async saveChannel() {
      const f = this.chForm;
      const body = {
        name: (f.name || '').trim(), baseUrl: (f.baseUrl || '').trim(), protocol: f.protocol,
        apiKey: (f.apiKey || '').trim(), models: (f.models || ''),
        timeoutSeconds: Number(f.timeoutSeconds) || 120,
      };
      if (!body.name || !body.baseUrl || !body.models) {
        notify('渠道名 / 端点 / 模型清单不能为空', 'error');
        return;
      }
      try {
        if (f.id) {
          await api.updateChannel(f.id, body);
          notify('渠道已更新', 'ok');
        } else {
          await api.createChannel(body);
          notify('渠道已新增', 'ok');
        }
        this.resetChannelForm();
        await loadChannels();
      } catch (err) {
        notify('保存失败：' + err.message, 'error');
      }
    },
    async setDefaultChannel(c) {
      try {
        await api.setDefaultChannel(c.id);
        await loadChannels();
        notify('已设为默认渠道：' + c.name, 'ok');
      } catch (err) {
        notify('设置失败：' + err.message, 'error');
      }
    },
    async delChannel(c) {
      if (!confirm('删除渠道「' + c.name + '」？')) return;
      try {
        await api.deleteChannel(c.id);
        await loadChannels();
        notify('已删除：' + c.name, 'ok');
      } catch (err) {
        notify('删除失败：' + err.message, 'error');
      }
    },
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
