package com.cardinal.agent.infra;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.context.event.ApplicationEnvironmentPreparedEvent;
import org.springframework.context.ApplicationListener;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;

import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.util.LinkedHashSet;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 横切：启动前自动清掉占用目标端口的残留进程（Windows 专用，用户要求，免手动 netstat/taskkill）。
 *
 * 时机：监听 ApplicationEnvironmentPreparedEvent——此时配置已解析完（知道 server.port），
 * Tomcat 还未绑定端口；排最低优先级确保 logback 已初始化、日志能正常输出。
 *
 * 实现：netstat -ano 解析 LISTENING 行取 PID → taskkill /F。仅 Windows；其他系统跳过并警告。
 * 可用 app.port-cleaner.enabled=false 关闭。
 */
@Order(Ordered.LOWEST_PRECEDENCE)
public class PortCleaner implements ApplicationListener<ApplicationEnvironmentPreparedEvent> {

    private static final Logger log = LoggerFactory.getLogger(PortCleaner.class);

    static final String ENABLED_KEY = "app.port-cleaner.enabled";
    static final String PORT_KEY = "server.port";
    private static final int DEFAULT_PORT = 8080;

    // 保护性跳过的系统保留 PID（System Idle / Kernel），防止误杀
    private static final long SYSTEM_IDLE_PID = 0L;
    private static final long SYSTEM_KERNEL_PID = 4L;

    private static final long PROCESS_TIMEOUT_SECONDS = 30L;
    /** netstat 行示例：TCP    0.0.0.0:8180    0.0.0.0:0    LISTENING    12345 */
    private static final Pattern LISTENING_LINE =
            Pattern.compile("^\\s*TCP\\s+(\\S+):(\\d+)\\s+\\S+\\s+LISTENING\\s+(\\d+)\\s*$");

    @Override
    public void onApplicationEvent(ApplicationEnvironmentPreparedEvent event) {
        if (!event.getEnvironment().getProperty(ENABLED_KEY, Boolean.class, true)) {
            log.info("[port-cleaner] 已通过 {}=false 关闭", ENABLED_KEY);
            return;
        }
        int port = event.getEnvironment().getProperty(PORT_KEY, Integer.class, DEFAULT_PORT);
        killPortOccupiers(port);
    }

    // ---------- 核心逻辑 ----------

    private static void killPortOccupiers(int port) {
        if (!System.getProperty("os.name", "").toLowerCase().contains("win")) {
            log.warn("[port-cleaner] 非 Windows 系统，跳过端口清理");
            return;
        }
        Set<Long> pids = findListeningPids(port);
        if (pids.isEmpty()) {
            log.info("[port-cleaner] 端口 {} 无占用进程，直接启动", port);
            return;
        }
        for (long pid : pids) {
            if (pid == SYSTEM_IDLE_PID || pid == SYSTEM_KERNEL_PID) {
                log.warn("[port-cleaner] PID {} 为系统保留进程，不杀（端口 {} 需人工排查）", pid, port);
                continue;
            }
            String processName = processName(pid);
            log.warn("[port-cleaner] 端口 {} 被占用，终止进程: PID={} ({})", port, pid, processName);
            int exitCode = execCapture("taskkill", "/F", "/PID", String.valueOf(pid)).exitCode();
            if (exitCode == 0) {
                log.info("[port-cleaner] 已终止 PID={}，端口 {} 释放", pid, port);
            } else {
                log.error("[port-cleaner] 终止 PID={} 失败, exitCode={}（可能权限不足）", pid, exitCode);
            }
        }
    }

    /** 解析 netstat，返回监听指定端口的 PID 集合（IPv4/IPv6 去重）。 */
    static Set<Long> findListeningPids(int port) {
        CommandResult result = execCapture("netstat", "-ano", "-p", "tcp");
        Set<Long> pids = new LinkedHashSet<>();
        for (String line : result.output().split("\\R")) {
            Matcher matcher = LISTENING_LINE.matcher(line);
            if (matcher.matches() && Integer.parseInt(matcher.group(2)) == port) {
                pids.add(Long.parseLong(matcher.group(3)));
            }
        }
        return pids;
    }

    /** 查进程名（仅用于日志）；查不到（刚退出/权限不足）返回"未知"。 */
    private static String processName(long pid) {
        CommandResult result = execCapture("tasklist", "/FI", "PID eq " + pid, "/FO", "CSV", "/NH");
        Matcher matcher = Pattern.compile("\"([^\"]+)\"").matcher(result.output());
        return matcher.find() ? matcher.group(1) : "未知";
    }

    // ---------- 进程执行工具 ----------

    /** 命令执行结果：stdout 文本 + 退出码。超时强杀并抛异常。 */
    record CommandResult(String output, int exitCode) {
    }

    /**
     * 执行命令并捕获输出。字符集用 ISO-8859-1 做字节保真解码：
     * 中文 Windows 上 netstat/tasklist 输出是 GBK，我们只正则提取 ASCII 段（PID/状态），
     * 保真解码即可，避免依赖平台默认字符集。
     */
    private static CommandResult execCapture(String... command) {
        Process process = null;
        try {
            process = new ProcessBuilder(command).redirectErrorStream(true).start();
            String output = readAll(process.getInputStream());
            boolean finished = process.waitFor(PROCESS_TIMEOUT_SECONDS, TimeUnit.SECONDS);
            if (!finished) {
                process.destroyForcibly();
                throw new IllegalStateException("命令超时: " + String.join(" ", command));
            }
            return new CommandResult(output, process.exitValue());
        } catch (IOException e) {
            throw new IllegalStateException("命令执行失败: " + String.join(" ", command), e);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("命令被中断: " + String.join(" ", command), e);
        } finally {
            if (process != null) {
                process.destroyForcibly(); // 幂等：已退出的进程调用无副作用
            }
        }
    }

    private static String readAll(InputStream inputStream) throws IOException {
        StringBuilder builder = new StringBuilder();
        try (InputStreamReader reader = new InputStreamReader(inputStream, StandardCharsets.ISO_8859_1)) {
            char[] buffer = new char[4096];
            int read;
            while ((read = reader.read(buffer)) != -1) {
                builder.append(buffer, 0, read);
            }
        }
        return builder.toString();
    }
}
