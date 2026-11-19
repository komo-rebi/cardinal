/**
 * API 层：所有后端调用的唯一出口。
 *
 * 统一错误语义：失败抛 Error，message = 后端 error 字段（前端直接展示）。
 */

async function unwrap(res) {
  const data = await res.json().catch(() => ({}));
  if (!res.ok) {
    const err = new Error(data.error || ('HTTP ' + res.status));
    err.status = res.status;
    err.data = data;
    throw err;
  }
  return data;
}

const json = (body) => ({
  method: 'POST',
  headers: { 'Content-Type': 'application/json' },
  body: JSON.stringify(body),
});

export const api = {
  // 模型清单（服务端声明：模型 id 与通道强绑定，前端不硬编码）
  models: () => fetch('/api/models').then(unwrap),

  // 会话
  sessions: () => fetch('/api/sessions').then(unwrap),
  session: (id) => fetch('/api/sessions/' + id).then(unwrap),
  archive: (id) => fetch('/api/sessions/' + id, { method: 'DELETE' }).then(unwrap),
  restore: (id) => fetch('/api/sessions/' + id + '/restore', { method: 'POST' }).then(unwrap),
  chat: (payload) => fetch('/api/chat', json(payload)).then(unwrap),

  /**
   * SSE 流式提问：POST /api/chat/stream，事件逐个回调 onEvent(event)，
   * 流结束后 resolve 最后一个事件（agent_completed / agent_failed）。
   * 事件自带 type 字段（ask_started/message_completed/tool_call_*…），见后端 ChatEvent。
   */
  chatStream: async (payload, onEvent) => {
    const res = await fetch('/api/chat/stream', json(payload));
    if (!res.ok) {
      const data = await res.json().catch(() => ({}));
      const err = new Error(data.error || ('HTTP ' + res.status));
      err.status = res.status;
      throw err;
    }
    const reader = res.body.getReader();
    const decoder = new TextDecoder();
    let buf = '';
    let last = null;
    for (;;) {
      const { done, value } = await reader.read();
      if (done) break;
      buf += decoder.decode(value, { stream: true });
      let idx;
      while ((idx = buf.indexOf('\n')) >= 0) {
        const line = buf.slice(0, idx).trim();
        buf = buf.slice(idx + 1);
        if (!line.startsWith('data:')) continue;
        try {
          last = JSON.parse(line.slice(5).trim());
          if (onEvent) onEvent(last);
        } catch { /* 坏行忽略，不炸流 */ }
      }
    }
    return last;
  },

  // Agent
  agents: () => fetch('/api/agents').then(unwrap),
  createAgent: (body) => fetch('/api/agents', json(body)).then(unwrap),
  updateAgent: (id, body) => fetch('/api/agents/' + id, { ...json(body), method: 'PUT' }).then(unwrap),
  deleteAgent: (id) => fetch('/api/agents/' + id, { method: 'DELETE' }).then(unwrap),

  // LLM 渠道（多模型配置：key 只存服务端，出参仅打码）
  channels: () => fetch('/api/channels').then(unwrap),
  createChannel: (body) => fetch('/api/channels', json(body)).then(unwrap),
  updateChannel: (id, body) => fetch('/api/channels/' + id, { ...json(body), method: 'PUT' }).then(unwrap),
  deleteChannel: (id) => fetch('/api/channels/' + id, { method: 'DELETE' }).then(unwrap),
  setDefaultChannel: (id) => fetch('/api/channels/' + id + '/default', { ...json({}), method: 'PUT' }).then(unwrap),

  // 工具
  tools: () => fetch('/api/tools').then(unwrap),
  createTool: (body) => fetch('/api/tools', json(body)).then(unwrap),
  updateTool: (id, body) => fetch('/api/tools/' + id, { ...json(body), method: 'PUT' }).then(unwrap),
  deleteTool: (id) => fetch('/api/tools/' + id, { method: 'DELETE' }).then(unwrap),
  setToolEnabled: (id, enabled) =>
    fetch('/api/tools/' + id + '/enabled', { ...json({ enabled }), method: 'PUT' }).then(unwrap),
};
