package com.study.agent.chat.domain.port;

import java.util.List;

/**
 * Port：agent（人设模板）仓储。
 *
 * agent 是"会话选 agent 发起"的模板实体：会话创建时绑定一个 agent 并定型人设，
 * 未来 model / tools / skills 等配置也挂在这张实体上（目标 12 平台的地基）。
 * 数据形状（record）定义在接口里，与 ChatSessionRepository 同一风格。
 */
public interface AgentRepository {

    /** 创建自定义 agent，返回 id（UUID）。 */
    String create(String name, String systemPrompt);

    /** 全量列表：内置 default 在前，其余按创建时间倒序；带被会话引用数（删除保护展示用）。 */
    List<AgentView> listAll();

    /** 编辑 name / systemPrompt（内置 default 允许编辑内容，但保留 builtin 标记）。返回是否命中。 */
    boolean update(String id, String name, String systemPrompt);

    /**
     * 删除 agent。内置 default 不可删；仍被会话引用的不可删（避免历史会话的人设漂移）。
     * 返回 null = 成功；否则返回拒绝原因（用于 409 展示）。
     */
    String delete(String id);

    /** agent 行。builtin = 内置 default（不可删）；sessionCount = 引用它的会话数。 */
    record AgentView(String id, String name, String systemPrompt, boolean builtin, int sessionCount) {
    }

    /** 按 id 取单个 agent；不存在返回 null（切换会话 agent 时校验用）。 */
    AgentView get(String id);
}
