package com.cardinal.agent;

import com.cardinal.agent.infra.DotEnv;
import com.cardinal.agent.infra.PortCleaner;
import com.cardinal.agent.chat.application.ChatAppService;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.context.ConfigurableApplicationContext;

import java.util.ArrayList;
import java.util.List;

/**
 * Spring Boot 启动类（harness 入口，ADR-0007）。
 *
 * 【本次目标】需求.md 目标 1「单轮对话」的 Spring Boot 化
 * 【完成标准】能发消息拿到回复，且能通过 system prompt 改变模型的人设/风格（人设在 ChatService）
 * 【当前进度】目标 1「单轮对话」+ 目标 2「多轮对话」已实现：同一 sessionId 连续提问，历史自动拼进 messages；待用户验证
 *
 * 运行：
 *   服务器模式  mvn spring-boot:run            → POST http://localhost:8180/api/chat（启动时自动清掉端口占用）
 *   一次性问答  mvn spring-boot:run -Dspring-boot.run.arguments="1+1等于几"  → 答完自动退出
 */
@SpringBootApplication
public class Application {

    private static final Logger log = LoggerFactory.getLogger(Application.class);

    /** Spring Boot 的启动参数前缀；带此前缀的参数不是 CLI 问题，必须过滤掉。 */
    private static final String SPRING_ARG_PREFIX = "--";

    public static void main(String[] args) {
        // 必须在 Spring 启动前灌入 .env，占位符 ${LLM_XXX} 才能解析到（不覆盖真实环境变量）
        DotEnv.loadToSystemProperties();

        SpringApplication application = new SpringApplication(Application.class);
        // 启动前自动终止占用 server.port 的残留进程（可用 app.port-cleaner.enabled=false 关闭）
        application.addListeners(new PortCleaner());
        ConfigurableApplicationContext context = application.run(args);

        // 一次性模式：命令行带了问题 → 答完即退；不带 → 保持服务器运行
        // 注意：--server.port=8281 这类 Spring 参数不是问题，必须剔除（否则会被当成提问）
        String question = extractQuestion(args);
        if (!question.isEmpty()) {
            try {
                // ask 现在返回完整结果（reply/usage/finishReason/trace），CLI 只取文本
                String reply = context.getBean(ChatAppService.class).ask(question).reply();
                System.out.println("AI> " + reply);
            } catch (RuntimeException e) {
                log.error("[cli] 一次性问答失败", e);
                System.out.println("(出错了，详见上方日志)");
            } finally {
                SpringApplication.exit(context);
            }
        }
    }

    /** 过滤掉 Spring Boot 的 --key=value 参数，剩余词拼接为 CLI 问题文本。 */
    private static String extractQuestion(String[] args) {
        List<String> words = new ArrayList<>();
        for (String arg : args) {
            if (!arg.startsWith(SPRING_ARG_PREFIX)) {
                words.add(arg);
            }
        }
        return String.join(" ", words).trim();
    }
}
