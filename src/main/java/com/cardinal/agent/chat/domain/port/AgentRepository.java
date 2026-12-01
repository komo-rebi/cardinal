package com.cardinal.agent.chat.domain.port;

import java.util.List;

/**
 * Port：agent（人设模板）仓储。
 *
 * agent = 人设 + 工具白名单（{@link com.cardinal.agent.chat.domain.model.entity.Agent} 聚合）：
 * 会话创建时绑定一个 agent 并定型，之后不可换——要换人设就开新会话。
 * 数据形状（record）定义在接口里，与 ChatSessionRepository 同一风格。
 */
public interface AgentRepository {

    /** 创建自定义 agent，返回 id（UUID）。toolIds 为工具白名单（空 = 全部放行）。 */
    String create(String name, String systemPrompt, List<String> toolIds);

    /** 全量列表：内置 default 在前，其余按创建时间倒序；带被会话引用数（删除保护展示用）。 */
    List<AgentView> listAll();

    /** 编辑 name / systemPrompt / 工具白名单（内置 default 允许编辑，保留 builtin 标记）。返回是否命中。 */
    boolean update(String id, String name, String systemPrompt, List<String> toolIds);

    /**
     * 删除 agent。内置 default 不可删；仍被会话引用的不可删（避免历史会话的人设漂移）。
     * 返回 null = 成功；否则返回拒绝原因（用于 409 展示）。
     */
    String delete(String id);

    /** agent 行。builtin = 内置 default（不可删）；sessionCount = 引用它的会话数；toolIds = 工具白名单。 */
    record AgentView(String id, String name, String systemPrompt, List<String> toolIds,
                     boolean builtin, int sessionCount) {
    }

    /** 按 id 取单个 agent；不存在返回 null（创建会话绑定时校验用）。 */
    AgentView get(String id);
}
