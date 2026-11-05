/**
 * Vue 3 global build 的 ESM 薄壳。
 *
 * 为什么需要：vendor 里的 vue.global.prod.js 是 UMD/IIFE 产物，没有 export 语法，
 * 直接 `import { reactive } from '.../vue.global.prod.js'` 会失败。
 * 这里从 window.Vue 取出 API 再导出，浏览器原生 ES Module 直接可用（无需打包构建）。
 */
const { createApp, reactive, ref, computed, watch, onMounted, nextTick, defineComponent, h } = window.Vue;
export { createApp, reactive, ref, computed, watch, onMounted, nextTick, defineComponent, h };
