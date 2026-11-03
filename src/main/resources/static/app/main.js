/**
 * 应用入口：装配 Vue 应用并挂载。
 *
 * 无构建步骤：浏览器原生 ES Module + vendor 里的 Vue 3 global build。
 * 目录约定：
 *   app/vue.js      Vue API 的 ESM 薄壳（global build 无 export）
 *   app/store.js    全局状态与业务动作
 *   app/api.js      后端调用出口
 *   app/utils.js    markdown/时间/JSON 工具
 *   app/components/ 视图组件
 */
import { createApp } from './vue.js';
import { state, loadConfig, loadUi, loadSessions, loadAgents, loadTools, notify } from './store.js';
import { initMarkdown, paintMarkdown } from './utils.js';
import { Sidebar, TopBar, MessageFlow, Composer } from './components/shell.js';
import { TraceView } from './components/trace.js';
import { Drawer, AgentPanel, ToolPanel, SettingsPanel } from './components/panels.js';

const App = {
  template: `
    <div class="app-shell" :class="{ 'sb-closed': !state.sidebarOpen }">
      <Sidebar />
      <main class="main">
        <TopBar />
        <nav class="view-tabs">
          <button class="view-tab" :class="{ active: state.activeTab === 'chat' }" @click="state.activeTab = 'chat'">对话</button>
          <button class="view-tab" :class="{ active: state.activeTab === 'trace' }" @click="state.activeTab = 'trace'">调用链</button>
        </nav>

        <section class="content">
          <MessageFlow v-if="state.activeTab === 'chat'" />
          <TraceView v-else />
        </section>

        <Composer v-if="state.activeTab === 'chat'" />
      </main>

      <Drawer />
      <transition name="toast">
        <div v-if="state.toast" class="toast" :class="state.toast.kind">{{ state.toast.text }}</div>
      </transition>
    </div>
  `,
  setup() {
    return { state };
  },
};

const app = createApp(App);

// v-md 指令：把 markdown 文本渲染成安全 HTML（marked + DOMPurify + 代码高亮）
app.directive('md', {
  mounted(el, binding) {
    paintMarkdown(el, binding.value);
  },
  updated(el, binding) {
    if (el.__mdRaw !== binding.value) {
      el.__mdRaw = binding.value;
      paintMarkdown(el, binding.value);
    }
  },
});

app.component('Sidebar', Sidebar);
app.component('TopBar', TopBar);
app.component('MessageFlow', MessageFlow);
app.component('Composer', Composer);
app.component('TraceView', TraceView);
app.component('Drawer', Drawer);
app.component('AgentPanel', AgentPanel);
app.component('ToolPanel', ToolPanel);
app.component('SettingsPanel', SettingsPanel);

// 启动
initMarkdown();
loadConfig();
loadUi();
loadSessions();
loadAgents();
loadTools();

// 全局错误兜底：不让一个接口失败白屏
window.addEventListener('unhandledrejection', (e) => {
  notify('操作失败：' + (e.reason && e.reason.message ? e.reason.message : e.reason), 'error');
});

app.mount('#app');
