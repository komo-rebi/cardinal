/**
 * 通用工具：markdown 渲染、时间、JSON 格式化、复制。
 *
 * 渲染安全：模型输出不可信 → marked 解析 + DOMPurify 消毒；vendor 加载失败降级纯文本（页面不能挂）。
 */

export function escapeHtml(s) {
  // " 也转义：多处把动态内容放进 title="..." 属性，不转义会被内容里的引号截断属性
  return String(s ?? '').replace(/&/g, '&amp;').replace(/</g, '&lt;').replace(/>/g, '&gt;').replace(/"/g, '&quot;');
}

let markedReady = false;
export function initMarkdown() {
  if (window.marked) {
    marked.use({ gfm: true, breaks: true }); // breaks：聊天里单个换行也断行，LLM 输出更符合直觉
    markedReady = true;
  }
}

/** markdown → 安全 HTML（供 v-md 指令使用）。 */
export function renderMarkdown(text) {
  const raw = String(text ?? '');
  if (!markedReady || !window.DOMPurify) return escapeHtml(raw);
  return DOMPurify.sanitize(marked.parse(raw));
}

/** 渲染到 DOM 并做后处理：外链新开页（防钓鱼）、代码高亮。 */
export function paintMarkdown(el, text) {
  el.innerHTML = renderMarkdown(text);
  el.classList.add('md');
  el.querySelectorAll('a[href]').forEach((a) => {
    a.target = '_blank';
    a.rel = 'noopener noreferrer';
  });
  if (window.hljs) {
    try {
      el.querySelectorAll('pre code').forEach((b) => hljs.highlightElement(b));
    } catch { /* 高亮失败不影响展示 */ }
  }
}

export function prettyJson(raw) {
  if (!raw) return '';
  try { return JSON.stringify(JSON.parse(raw), null, 2); } catch { return raw; }
}

export const nowTime = () => new Date().toLocaleTimeString('zh-CN', { hour12: false });

/** 历史消息只有响应时刻（HH:mm:ss），用上游耗时反推请求时刻。 */
export function shiftTime(hhmmss, deltaMs) {
  const parts = String(hhmmss || '').split(':').map(Number);
  if (parts.length !== 3 || parts.some(Number.isNaN)) return hhmmss || '—';
  const d = new Date(2000, 0, 1, parts[0], parts[1], parts[2]);
  d.setMilliseconds(d.getMilliseconds() - deltaMs);
  return d.toLocaleTimeString('zh-CN', { hour12: false });
}

/** 相对日期分组：今天 / 昨天 / 近 7 天 / 更早（主流 agent 侧栏的会话分组惯例）。 */
export function dateGroup(iso) {
  if (!iso) return '更早';
  const d = new Date(iso);
  if (Number.isNaN(d.getTime())) return '更早';
  const now = new Date();
  const startOfToday = new Date(now.getFullYear(), now.getMonth(), now.getDate()).getTime();
  const t = d.getTime();
  if (t >= startOfToday) return '今天';
  if (t >= startOfToday - 86400000) return '昨天';
  if (t >= startOfToday - 7 * 86400000) return '近 7 天';
  return '更早';
}

export async function copyText(text) {
  try {
    await navigator.clipboard.writeText(text ?? '');
    return true;
  } catch {
    return false;
  }
}

/** 从请求原文里取当次实际发送的 system（唯一真值：system 每轮现拼不入库）。 */
export function extractCallSystem(trace) {
  const raw = trace && trace.requestBody;
  if (!raw) return null;
  try {
    const first = (JSON.parse(raw).messages || [])[0];
    return first && first.role === 'system' ? String(first.content || '') : null;
  } catch { return null; }
}
