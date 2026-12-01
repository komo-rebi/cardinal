package com.cardinal.agent.chat.domain.port;

import com.cardinal.agent.chat.domain.model.valueobj.User;

import java.util.Optional;

/**
 * Port：用户仓储（独立聚合，独立 port——与 ChatSessionRepository 平级，不塞在一起）。
 *
 * 当前职责极薄：身份的存在性保证（ensure）与按 id 查找。无登录、无注册——
 * 用户由 API 调用方声明（缺省 u_local），ensure 负责首次出现时落库。
 * 登录引入后这里长出凭据校验，Session 聚合零改动（只认 userId 字符串）。
 */
public interface UserRepository {

    /** 用户不存在则落库（name 用缺省名），返回确保存在后的用户。 */
    User ensure(String userId);

    /** 按 id 查找；不存在返回 empty。 */
    Optional<User> findById(String userId);
}
