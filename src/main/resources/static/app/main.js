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
import { LucIcon } from './icons.js';
import { state, loadConfig, loadUi, loadSessions, loadAgents, loadTools, loadChannels, notify, toggleSidebar } from './store.js';
import { initMarkdown, paintMarkdown } from './utils.js';
import { Sidebar, TopBar, MessageFlow, Composer } from './components/shell.js';
import { TraceView } from './components/trace.js';
import { AgentPanel, ToolPanel, SettingsPanel } from './components/panels.js';
import {
  NAlert, NButton, NCard, NConfigProvider, NEmpty, NForm, NFormItem, NModal,
  NInput, NMessageProvider, NSelect, NSpin, NSwitch, NTag, NTooltip,
  themeOverrides,
} from './naive.js';

const App = {
  template: `
    <n-config-provider :theme-overrides="themeOverrides">
      <n-message-provider>
        <div class="app-shell" :class="{ 'sb-closed': !state.sidebarOpen }">
          <Sidebar />
          <div v-if="state.sidebarOpen" class="sb-scrim" @click="toggleSidebar()"></div>
          <main class="main">
            <TopBar />
            <!-- 对话/调用链两个视图共用 Tab；管理页是独立整页（无 Tab） -->
            <nav v-if="isChatView" class="view-tabs" role="tablist">
              <button class="view-tab" :class="{ active: state.view === 'chat' }"
                      @click="state.view = 'chat'">对话</button>
              <button class="view-tab" :class="{ active: state.view === 'trace' }"
                      @click="state.view = 'trace'">调用链</button>
            </nav>

            <section class="content" :class="{ 'content-page': !isChatView }">
              <MessageFlow v-if="state.view === 'chat'" />
              <TraceView v-else-if="state.view === 'trace'" />
              <AgentPanel v-else-if="state.view === 'agents'" />
              <ToolPanel v-else-if="state.view === 'tools'" />
              <SettingsPanel v-else-if="state.view === 'settings'" />
            </section>

            <Composer v-if="state.view === 'chat'" />
          </main>
        </div>
      </n-message-provider>
    </n-config-provider>
  `,
  setup() {
    return { state, toggleSidebar, themeOverrides };
  },
  computed: {
    isChatView() { return this.state.view === 'chat' || this.state.view === 'trace'; },
  },
};

const app = createApp(App);

// 图标系统：Lucide 细线条 SVG（stroke=currentColor 跟随文字色），全站统一替换 emoji
app.component('luc-icon', LucIcon);

// 通用控件走 naive-ui（组件库）；骨架（布局/消息流/工具卡片）保持手写——组件库给不了 agent 界面的形态
app.component('NAlert', NAlert);
app.component('NButton', NButton);
app.component('NCard', NCard);
app.component('NEmpty', NEmpty);
app.component('NInput', NInput);
app.component('NMessageProvider', NMessageProvider);
app.component('NSelect', NSelect);
app.component('NSpin', NSpin);
app.component('NSwitch', NSwitch);
app.component('NTag', NTag);
app.component('NTooltip', NTooltip);
app.component('NConfigProvider', NConfigProvider);
app.component('NForm', NForm);
app.component('NFormItem', NFormItem);
app.component('NModal', NModal);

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
app.component('AgentPanel', AgentPanel);
app.component('ToolPanel', ToolPanel);
app.component('SettingsPanel', SettingsPanel);

// 启动
initMarkdown();
loadConfig();
loadUi();

/**
 * 启动数据加载：带重试。
 * 为什么重试：后端刚重启/数据库短暂未就绪时，首屏四个并发请求可能全挂，
 * 结果是“会话列表空、agent 0、工具 0、模型没名字”，看起来像功能坏了——实际是没拉到数据。
 * 重试 + 失败提示让这种情况自愈或至少可见。
 */
async function bootstrap(attempt = 1) {
  const results = await Promise.all([loadSessions(), loadAgents(), loadTools(), loadChannels()]);
  const failed = results.filter((ok) => !ok).length;
  if (failed > 0 && attempt < 4) {
    setTimeout(() => bootstrap(attempt + 1), 800 * attempt);
    return;
  }
  if (failed > 0) {
    notify('部分数据加载失败：后端可能刚启动，请刷新页面', 'error');
  }
}
bootstrap();

// 全局错误兜底：不让一个接口失败白屏
window.addEventListener('unhandledrejection', (e) => {
  notify('操作失败：' + (e.reason && e.reason.message ? e.reason.message : e.reason), 'error');
});

app.mount('#app');
