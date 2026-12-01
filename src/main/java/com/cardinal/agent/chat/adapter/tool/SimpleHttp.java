package com.cardinal.agent.chat.adapter.tool;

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
            // 跟随终端代理环境变量（HTTPS_PROXY/HTTP_PROXY）：JDK HttpClient 默认直连，
            // 而 open-meteo 这类境外 API 直连被墙——curl 能通（走代理）Java 却超时的根因就在这。
            // 没配代理变量时保持默认行为（直连）。
            .proxy(proxyFromEnv())
            .build();

    /** 从环境变量解析代理（支持带/不带 scheme），解析失败回退默认（直连）。 */
    private static java.net.ProxySelector proxyFromEnv() {
        String proxy = firstNonBlank(System.getenv("HTTPS_PROXY"), System.getenv("https_proxy"),
                System.getenv("HTTP_PROXY"), System.getenv("http_proxy"));
        if (proxy == null) {
            return java.net.ProxySelector.getDefault();
        }
        try {
            URI u = URI.create(proxy.contains("://") ? proxy : "http://" + proxy);
            int port = u.getPort() > 0 ? u.getPort() : 80;
            return java.net.ProxySelector.of(new java.net.InetSocketAddress(u.getHost(), port));
        } catch (Exception e) {
            return java.net.ProxySelector.getDefault();
        }
    }

    private static String firstNonBlank(String... values) {
        for (String v : values) {
            if (v != null && !v.isBlank()) {
                return v;
            }
        }
        return null;
    }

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
