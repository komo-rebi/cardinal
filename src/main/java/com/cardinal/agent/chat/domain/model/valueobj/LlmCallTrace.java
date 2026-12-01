package com.cardinal.agent.chat.domain.model.valueobj;

/**
 * 值对象：一次 LLM 调用的"协议原文"记录（ADR-0008）。
 *
 * 【本次目标】学习计划 1-2 调用解剖：把线上字节原样带给界面
 * 【完成标准】界面上能同时看到请求体、响应体、HTTP 状态、耗时
 *
 * 为什么保留原始字符串而不是二次解析：界面要看到的就是"线上真实发了什么、
 * 上游真实回了什么"，任何再加工都会失真。解析后的结构化视图由使用方自行处理。
 *
 * @param url          完整请求地址（含路径，不含密钥）
 * @param requestBody  请求体 JSON 原文
 * @param responseBody 响应体 JSON 原文（非 2xx 时也保留，便于排查）
 * @param httpStatus   HTTP 状态码
 * @param elapsedMillis 从发起到收到响应的耗时（毫秒）
 */
public record LlmCallTrace(
        String url,
        String requestBody,
        String responseBody,
        int httpStatus,
        long elapsedMillis
) {
}
