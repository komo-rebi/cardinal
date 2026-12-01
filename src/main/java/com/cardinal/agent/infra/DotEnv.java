package com.cardinal.agent.infra;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.Map;

/**
 * 横切：启动前把工作目录的 .env 灌入 JVM 系统属性，让 Spring 的 ${LLM_XXX} 占位符能解析到它。
 *
 * 优先级设计（ADR-0007）：真实环境变量 > .env > application.yml 默认值——
 * 即 .env 只补缺，不覆盖已存在的系统属性或环境变量。
 * 纯 JDK 实现，零第三方依赖；手写加载器顺便理解配置加载原理（ADR-0006）。
 */
public final class DotEnv {

    public static final String DOT_ENV_FILE = ".env";
    private static final String COMMENT_PREFIX = "#";
    private static final String KEY_VALUE_SEPARATOR = "=";

    private DotEnv() {
        // 纯静态工具类，禁止实例化
    }

    /** 在 SpringApplication.run 之前调用；.env 不存在则静默跳过。 */
    public static void loadToSystemProperties() {
        for (Map.Entry<String, String> entry : readDotEnv().entrySet()) {
            if (System.getProperty(entry.getKey()) == null && System.getenv(entry.getKey()) == null) {
                System.setProperty(entry.getKey(), entry.getValue());
            }
        }
    }

    private static Map<String, String> readDotEnv() {
        Path dotEnv = Path.of(DOT_ENV_FILE);
        if (!Files.exists(dotEnv)) {
            return Map.of();
        }
        try {
            Map<String, String> result = new HashMap<>();
            for (String line : Files.readAllLines(dotEnv)) {
                String trimmed = line.trim();
                if (trimmed.isEmpty() || trimmed.startsWith(COMMENT_PREFIX)) {
                    continue;
                }
                int separatorIndex = trimmed.indexOf(KEY_VALUE_SEPARATOR);
                if (separatorIndex <= 0) {
                    continue; // 非法行直接跳过，不让一个坏行卡死启动
                }
                String key = trimmed.substring(0, separatorIndex).trim();
                String value = unquote(trimmed.substring(separatorIndex + 1).trim());
                result.put(key, value);
            }
            return result;
        } catch (IOException e) {
            throw new IllegalStateException("读取 .env 失败: " + dotEnv.toAbsolutePath(), e);
        }
    }

    /** 去掉值两侧可选的成对引号。 */
    private static String unquote(String value) {
        if (value.length() >= 2
                && ((value.startsWith("\"") && value.endsWith("\""))
                || (value.startsWith("'") && value.endsWith("'")))) {
            return value.substring(1, value.length() - 1);
        }
        return value;
    }
}
