package com.cardinal.agent.chat.domain.model.valueobj;

/**
 * 值对象：一轮提问执行时间线的单条记录（学习计划 3-2 可观测性强化）。
 *
 * 为什么需要：一次提问实际是"多跳 LLM 调用 + 工具执行 + 落库动作"的序列，
 * 旧 trace 只保留最后一跳（变量被覆盖），调用链页面看不到全貌。
 * 时间线按发生顺序逐条追加，每条标注它最终存在哪里（db/log/memory）——
 * 排查问题时能立刻知道"这个现象去数据库查还是去日志查"。
 *
 * 【树化】id/parentId 让单轮时间线从平铺流水账升级为因果树（pi 式 id/parentId 结构）：
 *   user_in（顶层）← llm_call_N ← tool_exec_N（工具块挂当前跳）
 *   assistant_saved（顶层）
 * id 用单轮内语义标识（"user_in"/"llm_call_1"/"tool_exec_2"…，每轮 timeline 独立作用域）；
 * parentId 为 null = 顶层。旧数据（无 id/parentId 字段）前端平铺渲染，向后兼容。
 *
 * @param id          单轮内唯一标识（语义 id，如 "llm_call_1"）；旧数据为 null
 * @param parentId    父条目 id（因果挂接：tool_exec 挂它所属的 llm_call）；顶层/旧数据为 null
 * @param at          ISO-8601 本地时间戳（发生时刻）
 * @param phase       阶段：user_in / llm_call / tool_exec / assistant_saved
 * @param title       展示标题（如 "模型调用 #1"、"工具执行 geocode"）
 * @param storage     存储位置：db（已落库）/ log（仅应用日志）/ memory（仅随响应返回，刷新即失）
 * @param storageNote 存储位置的人类描述（如 "chat_message 表 params_json 列"）
 * @param detail      详情 JSON 原文（LLM 调用=请求+响应全文；工具=点单+结果），可 null
 */
public record TimelineEntry(
        String id,
        String parentId,
        String at,
        String phase,
        String title,
        String storage,
        String storageNote,
        String detail
) {
    public static final String DB = "db";
    public static final String LOG = "log";
    public static final String MEMORY = "memory";

    /** 顶层单例阶段条目（id=phase，parent=null）：user_in / assistant_saved 这类单轮内唯一的阶段。 */
    public static TimelineEntry now(String phase, String title, String storage, String storageNote, String detail) {
        return nowAt(phase, null, phase, title, storage, storageNote, detail);
    }

    /** 树化条目：显式 id 与父条目（null = 顶层）。llm_call_N / tool_exec_N 这类多跳阶段用。 */
    public static TimelineEntry nowAt(String id, String parentId, String phase, String title, String storage,
                                      String storageNote, String detail) {
        return new TimelineEntry(id, parentId, java.time.LocalDateTime.now().toString(),
                phase, title, storage, storageNote, detail);
    }
}
