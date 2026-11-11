package com.study.agent.chat.domain.model;

import java.time.LocalDateTime;
import java.util.Map;

/**
 * 领域对象：会话事件（SessionEvent）——"已经发生的既成事实"的类型化留痕。
 *
 * 【为什么存在】agent 切换等操作此前以 role=event 的字符串消息混在 chat_message 表，
 * 类型藏在 meta_json 的 "type" 字段里（字符串魔法值）。领域事件类型化后：
 *   - 事件有名字（EventType 枚举），新增事件类型 = 加枚举值，不再是拼字符串
 *   - 事件是不可变事实：发生时刻、载荷一旦写入不再更改（record）
 *   - 每条事件独立可寻址（属于 Session 聚合内的实体，按发生顺序排列）
 *
 * 【事件与消息的区别】事件不进模型上下文（模型不需要知道"你被切换过"），
 * 也不占滑动窗口名额——它是给人（审计/追溯）看的，不是给模型看的。
 */
public record SessionEvent(String sessionId, EventType type, String content, Map<String, Object> payload,
                           String parentEntryId, LocalDateTime at) {

    /** 事件类型：code 是落库到 params_json 的稳定标识（已有数据兼容，不可改名）。 */
    public enum EventType {
        /** 中途切换会话绑定的 agent（DSH agentPreset.select 语义的留痕）。 */
        AGENT_SWITCH("agent_switch");

        private final String code;

        EventType(String code) {
            this.code = code;
        }

        /** 落库标识（与历史 meta_json 数据一致）。 */
        public String code() {
            return code;
        }
    }

    /** 工厂：发生时刻=现在（事件的 at 是事实发生时间，不由调用方指定）；挂在 parentEntryId 下（null = 树根）。 */
    public static SessionEvent now(String sessionId, EventType type, String content,
                                   Map<String, Object> payload, String parentEntryId) {
        return new SessionEvent(sessionId, type, content, payload, parentEntryId, LocalDateTime.now());
    }
}
