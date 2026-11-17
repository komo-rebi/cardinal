/**
 * naive-ui 的 ESM 薄壳 + 主题。
 *
 * 为什么需要薄壳：vendor 里是 UMD 版（window.naive），不是 ESM，
 * 直接 import { NButton } from '...naive-ui.prod.js' 会失败（同 vue.js 薄壳的思路）。
 *
 * 为什么用 UMD 全量版而不是 es/ 组件级 ESM：
 * - es/ 里每个组件 import 裸模块名 'vue'，浏览器原生 ESM 解析不了（需 import map + 换 ESM 版 Vue）
 * - 零构建下无法 tree-shake（es/ 会被拉成几百个请求），UMD 全量 2.1MB 本地加载无感
 *
 * 组件只在这里导出一次，各组件文件直接 import 使用。
 */
const naive = window.naive;

/** 独立调用版 message（不需要在组件树里挂 NMessageProvider，store 里也能弹提示）。 */
export const { message } = naive.createDiscreteApi(['message']);

export const {
  NAlert, NBadge, NButton, NCard, NConfigProvider, NDrawer, NDrawerContent, NModal,
  NEmpty, NForm, NFormItem, NInput, NMessageProvider, NSelect, NSpace, NSpin,
  NSwitch, NTabPane, NTabs, NTag, NTooltip,
} = naive;

/**
 * 主题覆盖：主色与页面设计变量对齐（--pri: #2f6feb），
 * 免得组件库是蓝紫、页面是蓝，两套蓝打架。
 */
export const themeOverrides = {
  common: {
    primaryColor: '#2f6feb',
    primaryColorHover: '#2559c4',
    primaryColorPressed: '#1d4ed8',
    primaryColorSuppl: '#2f6feb',
    borderRadius: '8px',
    fontSize: '13px',
  },
};
