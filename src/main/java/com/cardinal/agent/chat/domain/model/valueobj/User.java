package com.cardinal.agent.chat.domain.model.valueobj;

import java.time.LocalDateTime;

/**
 * 领域对象：操作者（User）——多用户聚合的身份标识。
 *
 * 【为什么现在立起来】未来是多用户系统。User 一旦出现，Session 聚合的边界立即收紧：
 *   1. chat_session 携带 user_id（归属，创建时定型）
 *   2. 会话列表按 user_id 过滤（看不到别人的）
 *   3. 一切会话操作先校验归属（改不了别人的）
 * 这三条不变量落在 ChatAppService / ChatSessionRepository，不在本类——
 * User 是"谁"的定义，归属规则是 Session 聚合的规则。
 *
 * 【当前形态】无登录（鉴权是接口层未来的事）：身份由 API 调用方声明（请求带 userId，
 * 缺省 = u_local 本机用户）。因此本类暂时是纯读模型（record）：id + name + 创建时间。
 * 登录引入后，密码/凭据等可变状态加入，届时从 record 升级为 class + 私有构造。
 *
 * 【跨聚合引用】Session 只存 user_id 字符串，不持有本对象（跨聚合 id 引用铁律）。
 */
public record User(String id, String name, LocalDateTime createdAt) {

    /** 本机默认用户：无登录时代的隐式身份显式化（历史会话全部归属它）。 */
    public static final String LOCAL_ID = "u_local";
    public static final String LOCAL_NAME = "本机用户";
}
