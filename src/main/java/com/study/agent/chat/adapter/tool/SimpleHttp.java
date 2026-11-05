package com.study.agent.chat.adapter.tool;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;

/**
 * 天气工具族的共享 HTTP GET（包私有，仅供本包工具使用）。
 *
 * 为什么单独抽出来：JDK HttpClient 实例线程安全且内置连接池，
 * 官方推荐全应用共享一个实例——两个天气工具共用它，连接可复用。
 * 失败语义与 Tool 契约一致：不抛异常，返回 null 由调用方转成 fail-visible 文本。
 */
final class SimpleHttp {

    private static final HttpClient CLIENT = HttpClient.newBuilder()
            .connectTimeout(Duration.ofSeconds(10))
            .build();

    private SimpleHttp() {
    }

    /** GET 一个返回 JSON 的 URL；失败返回 null（调用方转成给模型看的失败说明）。 */
    static String getJson(String url) {
        try {
            HttpRequest request = HttpRequest.newBuilder()
                    .uri(URI.create(url))
                    .header("Accept", "application/json")
                    .timeout(Duration.ofSeconds(10))
                    .GET()
                    .build();
            HttpResponse<String> resp = CLIENT.send(request, HttpResponse.BodyHandlers.ofString());
            if (resp.statusCode() != 200) {
                return null;
            }
            return resp.body();
        } catch (IOException | InterruptedException e) {
            if (e instanceof InterruptedException) {
                Thread.currentThread().interrupt();
            }
            return null;
        }
    }
}
