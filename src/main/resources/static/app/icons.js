/**
 * Lucide 图标（本地化按需抽取）——来源 lucide v0.469.0 · ISC License
 * https://github.com/lucide-icons/lucide · 24x24 网格 / 2px 细线条 / stroke=currentColor
 *
 * 零构建方案：从官方 UMD 包抽取用到的图标节点树生成本文件（ESM 直接 import），
 * 不引字体、不引运行时库。新增图标：在下方 ICONS 里加一行（path 数据从 lucide.dev 复制）。
 */
import { h } from './vue.js';

const ICONS = {
  'bot': ["<path d=\"M12 8V4H8\"></path>","<rect x=\"4\" y=\"8\" rx=\"2\"></rect>","<path d=\"M2 14h2\"></path>","<path d=\"M20 14h2\"></path>","<path d=\"M15 13v2\"></path>","<path d=\"M9 13v2\"></path>"],
  'brain-circuit': ["<path d=\"M12 5a3 3 0 1 0-5.997.125 4 4 0 0 0-2.526 5.77 4 4 0 0 0 .556 6.588A4 4 0 1 0 12 18Z\"></path>","<path d=\"M9 13a4.5 4.5 0 0 0 3-4\"></path>","<path d=\"M6.003 5.125A3 3 0 0 0 6.401 6.5\"></path>","<path d=\"M3.477 10.896a4 4 0 0 1 .585-.396\"></path>","<path d=\"M6 18a4 4 0 0 1-1.967-.516\"></path>","<path d=\"M12 13h4\"></path>","<path d=\"M12 18h6a2 2 0 0 1 2 2v1\"></path>","<path d=\"M12 8h8\"></path>","<path d=\"M16 8V5a2 2 0 0 1 2-2\"></path>","<circle cx=\"16\" cy=\"13\" r=\".5\"></circle>","<circle cx=\"18\" cy=\"3\" r=\".5\"></circle>","<circle cx=\"20\" cy=\"21\" r=\".5\"></circle>","<circle cx=\"20\" cy=\"8\" r=\".5\"></circle>"],
  'wrench': ["<path d=\"M14.7 6.3a1 1 0 0 0 0 1.4l1.6 1.6a1 1 0 0 0 1.4 0l3.77-3.77a6 6 0 0 1-7.94 7.94l-6.91 6.91a2.12 2.12 0 0 1-3-3l6.91-6.91a6 6 0 0 1 7.94-7.94l-3.76 3.76z\"></path>"],
  'settings': ["<path d=\"M12.22 2h-.44a2 2 0 0 0-2 2v.18a2 2 0 0 1-1 1.73l-.43.25a2 2 0 0 1-2 0l-.15-.08a2 2 0 0 0-2.73.73l-.22.38a2 2 0 0 0 .73 2.73l.15.1a2 2 0 0 1 1 1.72v.51a2 2 0 0 1-1 1.74l-.15.09a2 2 0 0 0-.73 2.73l.22.38a2 2 0 0 0 2.73.73l.15-.08a2 2 0 0 1 2 0l.43.25a2 2 0 0 1 1 1.73V20a2 2 0 0 0 2 2h.44a2 2 0 0 0 2-2v-.18a2 2 0 0 1 1-1.73l.43-.25a2 2 0 0 1 2 0l.15.08a2 2 0 0 0 2.73-.73l.22-.39a2 2 0 0 0-.73-2.73l-.15-.08a2 2 0 0 1-1-1.74v-.5a2 2 0 0 1 1-1.74l.15-.09a2 2 0 0 0 .73-2.73l-.22-.38a2 2 0 0 0-2.73-.73l-.15.08a2 2 0 0 1-2 0l-.43-.25a2 2 0 0 1-1-1.73V4a2 2 0 0 0-2-2z\"></path>","<circle cx=\"12\" cy=\"12\" r=\"3\"></circle>"],
  'menu': ["<line x1=\"4\" x2=\"20\" y1=\"12\" y2=\"12\"></line>","<line x1=\"4\" x2=\"20\" y1=\"6\" y2=\"6\"></line>","<line x1=\"4\" x2=\"20\" y1=\"18\" y2=\"18\"></line>"],
  'search': ["<circle cx=\"11\" cy=\"11\" r=\"8\"></circle>","<path d=\"m21 21-4.3-4.3\"></path>"],
  'archive': ["<rect x=\"2\" y=\"3\" rx=\"1\"></rect>","<path d=\"M4 8v11a2 2 0 0 0 2 2h12a2 2 0 0 0 2-2V8\"></path>","<path d=\"M10 12h4\"></path>"],
  'undo-2': ["<path d=\"M9 14 4 9l5-5\"></path>","<path d=\"M4 9h10.5a5.5 5.5 0 0 1 5.5 5.5a5.5 5.5 0 0 1-5.5 5.5H11\"></path>"],
  'user': ["<path d=\"M19 21v-2a4 4 0 0 0-4-4H9a4 4 0 0 0-4 4v2\"></path>","<circle cx=\"12\" cy=\"7\" r=\"4\"></circle>"],
  'database': ["<ellipse cx=\"12\" cy=\"5\" rx=\"9\" ry=\"3\"></ellipse>","<path d=\"M3 5V19A9 3 0 0 0 21 19V5\"></path>","<path d=\"M3 12A9 3 0 0 0 21 12\"></path>"],
  'message-square': ["<path d=\"M21 15a2 2 0 0 1-2 2H7l-4 4V5a2 2 0 0 1 2-2h14a2 2 0 0 1 2 2z\"></path>"],
  'workflow': ["<rect x=\"3\" y=\"3\" rx=\"2\"></rect>","<path d=\"M7 11v4a2 2 0 0 0 2 2h4\"></path>","<rect x=\"13\" y=\"13\" rx=\"2\"></rect>"],
  'sparkles': ["<path d=\"M9.937 15.5A2 2 0 0 0 8.5 14.063l-6.135-1.582a.5.5 0 0 1 0-.962L8.5 9.936A2 2 0 0 0 9.937 8.5l1.582-6.135a.5.5 0 0 1 .963 0L14.063 8.5A2 2 0 0 0 15.5 9.937l6.135 1.581a.5.5 0 0 1 0 .964L15.5 14.063a2 2 0 0 0-1.437 1.437l-1.582 6.135a.5.5 0 0 1-.963 0z\"></path>","<path d=\"M20 3v4\"></path>","<path d=\"M22 5h-4\"></path>","<path d=\"M4 17v2\"></path>","<path d=\"M5 18H3\"></path>"],
  'square-pen': ["<path d=\"M12 3H5a2 2 0 0 0-2 2v14a2 2 0 0 0 2 2h14a2 2 0 0 0 2-2v-7\"></path>","<path d=\"M18.375 2.625a1 1 0 0 1 3 3l-9.013 9.014a2 2 0 0 1-.853.505l-2.873.84a.5.5 0 0 1-.62-.62l.84-2.873a2 2 0 0 1 .506-.852z\"></path>"],
  'arrow-up': ["<path d=\"m5 12 7-7 7 7\"></path>","<path d=\"M12 19V5\"></path>"],
  'arrow-left': ["<path d=\"m12 19-7-7 7-7\"></path>","<path d=\"M19 12H5\"></path>"],
  'zap': ["<path d=\"M4 14a1 1 0 0 1-.78-1.63l9.9-10.2a.5.5 0 0 1 .86.46l-1.92 6.02A1 1 0 0 0 13 10h7a1 1 0 0 1 .78 1.63l-9.9 10.2a.5.5 0 0 1-.86-.46l1.92-6.02A1 1 0 0 0 11 14z\"></path>"],
  'clock': ["<circle cx=\"12\" cy=\"12\" r=\"10\"></circle>","<polyline points=\"12 6 12 12 16 14\"></polyline>"],
  'trash-2': ["<path d=\"M3 6h18\"></path>","<path d=\"M19 6v14c0 1-1 2-2 2H7c-1 0-2-1-2-2V6\"></path>","<path d=\"M8 6V4c0-1 1-2 2-2h4c1 0 2 1 2 2v2\"></path>","<line x1=\"10\" x2=\"10\" y1=\"11\" y2=\"17\"></line>","<line x1=\"14\" x2=\"14\" y1=\"11\" y2=\"17\"></line>"],
  'circle-help': ["<circle cx=\"12\" cy=\"12\" r=\"10\"></circle>","<path d=\"M9.09 9a3 3 0 0 1 5.83 1c0 2-3 3-3 3\"></path>","<path d=\"M12 17h.01\"></path>"],
  'history': ["<path d=\"M3 12a9 9 0 1 0 9-9 9.75 9.75 0 0 0-6.74 2.74L3 8\"></path>","<path d=\"M3 3v5h5\"></path>","<path d=\"M12 7v5l4 2\"></path>"],
  'boxes': ["<path d=\"M2.97 12.92A2 2 0 0 0 2 14.63v3.24a2 2 0 0 0 .97 1.71l3 1.8a2 2 0 0 0 2.06 0L12 19v-5.5l-5-3-4.03 2.42Z\"></path>","<path d=\"m7 16.5-4.74-2.85\"></path>","<path d=\"m7 16.5 5-3\"></path>","<path d=\"M7 16.5v5.17\"></path>","<path d=\"M12 13.5V19l3.97 2.38a2 2 0 0 0 2.06 0l3-1.8a2 2 0 0 0 .97-1.71v-3.24a2 2 0 0 0-.97-1.71L17 10.5l-5 3Z\"></path>","<path d=\"m17 16.5-5-3\"></path>","<path d=\"m17 16.5 4.74-2.85\"></path>","<path d=\"M17 16.5v5.17\"></path>","<path d=\"M7.97 4.42A2 2 0 0 0 7 6.13v4.37l5 3 5-3V6.13a2 2 0 0 0-.97-1.71l-3-1.8a2 2 0 0 0-2.06 0l-3 1.8Z\"></path>","<path d=\"M12 8 7.26 5.15\"></path>","<path d=\"m12 8 4.74-2.85\"></path>","<path d=\"M12 13.5V8\"></path>"],
};

// 节点树 -> svg 内部标记字符串（壳层由 LucIcon 组件统一渲染）
function innerMarkup(nodes) {
  return (nodes || []).join('');
}

/**
 * 全局图标组件：<luc-icon name="bot" :size="16"/>
 * stroke=currentColor 跟随文字颜色，size 控制宽高（默认 16）。
 */
export const LucIcon = {
  name: 'LucIcon',
  props: { name: { type: String, required: true }, size: { type: [Number, String], default: 16 } },
  computed: { markup() { return innerMarkup(ICONS[this.name]); } },
  render() {
    if (!this.markup) return h('span');
    return h('svg', {
      width: Number(this.size), height: Number(this.size),
      viewBox: '0 0 24 24', fill: 'none',
      stroke: 'currentColor', 'stroke-width': 2,
      'stroke-linecap': 'round', 'stroke-linejoin': 'round',
      class: 'luc-icon', 'aria-hidden': 'true',
      innerHTML: this.markup,
    });
  },
};
