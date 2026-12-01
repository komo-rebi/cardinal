package com.cardinal.agent.chat.domain.port;

import java.util.List;

import com.cardinal.agent.chat.domain.model.entity.LlmChannel;

/**
 * Port：LLM 渠道仓储——多渠道配置的 CRUD + 默认渠道指派。
 *
 * 【读法分离】两种读法服务两种调用方，契约上就把 key 的可见性分开：
 * - ChannelView（key 打码）：给接口层/前端列表用，完整 key 永不出服务端；
 * - LlmChannel 聚合（完整 key）：只给应用服务发请求用（loadAggregate/loadDefaultAggregate）。
 *
 * 【默认渠道】全表恰好一行 is_default=true：setDefault 时仓储负责把旧的清掉（唯一性由仓储保证）。
 */
public interface LlmChannelRepository {

    /** 渠道视图（key 打码，前端安全形态）。 */
    record ChannelView(String id, String name, String baseUrl, String protocol, String maskedKey,
                       List<String> models, int timeoutSeconds, boolean defaultChannel) {
    }

    /** 全量列表（default 在前，其余按创建时间正序）。 */
    List<ChannelView> listAll();

    /** 按 id 取视图；不存在返回 null。 */
    ChannelView get(String id);

    /** 默认渠道视图；不存在返回 null（首次 seed 失败等异常场景）。 */
    ChannelView findDefault();

    /** 加载完整聚合（含完整 key，发请求用）；不存在返回 null。 */
    LlmChannel loadAggregate(String id);

    /** 加载默认渠道聚合；不存在返回 null。 */
    LlmChannel loadDefaultAggregate();

    /** 新建渠道，返回 id（UUID）。 */
    String create(String name, String baseUrl, String protocol, String apiKey,
                  List<String> models, int timeoutSeconds);

    /**
     * 编辑渠道。apiKey 传 null/空白 = 保持原值（前端回显的是打码 key，不能回写）。
     * 返回 null = 成功；否则返回拒绝原因。
     */
    String update(String id, String name, String baseUrl, String protocol, String apiKey,
                  List<String> models, int timeoutSeconds);

    /**
     * 删除渠道。默认渠道不可删（系统要有唯一可用出口）。
     * 返回 null = 成功；否则返回拒绝原因（接口层 409 展示）。
     */
    String delete(String id);

    /** 设为默认渠道（旧的默认自动让位）。返回是否命中。 */
    boolean setDefault(String id);
}
