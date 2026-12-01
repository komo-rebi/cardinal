package com.cardinal.agent.chat.adapter.tool;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.cardinal.agent.chat.adapter.persistence.PostgresToolRepository;
import com.cardinal.agent.chat.domain.model.entity.ToolDefinition;
import com.cardinal.agent.chat.domain.port.Tool;
import com.cardinal.agent.chat.domain.port.ToolRegistry;
import jakarta.annotation.PostConstruct;
import org.springframework.context.annotation.DependsOn;
import org.springframework.stereotype.Component;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Function;
import java.util.stream.Collectors;

/**
 * ToolRegistry 端口实现：Bean 工具 + 库内自定义工具的统一装配点。
 *
 * 装配逻辑（enabledTools 每请求调用，代价 = 一次查表，学习项目可接受）：
 * - enabled 行 name 命中 Spring Bean → 直接用 Bean 实例（进程内插件）
 * - 否则视为 custom HTTP 工具 → 用 http_json 实例化 HttpTool（进程外）
 * 未来接 MCP：新增一种行来源/实例化分支即可，端口与消费方不变。
 *
 * 启动时把所有 Bean 工具 upsert 进 tool 表：界面上"系统工具"分区就是这么来的。
 * 说明书以代码为准（每次启动覆盖），enabled 用户可控（关过就一直关着，直到用户再打开）。
 */
@Component
@DependsOn("postgresToolRepository") // 先建表再 upsert（同类内 @PostConstruct 顺序不保证跨 Bean）
public class RegistryToolRegistry implements ToolRegistry {

    private static final Logger log = LoggerFactory.getLogger(RegistryToolRegistry.class);

    private final List<Tool> systemBeans; // Spring 自动收集的进程内工具（插件层）
    private final PostgresToolRepository repository;
    private final ObjectMapper mapper;

    public RegistryToolRegistry(List<Tool> systemBeans, PostgresToolRepository repository, ObjectMapper mapper) {
        this.systemBeans = systemBeans;
        this.repository = repository;
        this.mapper = mapper;
    }

    @PostConstruct
    void syncSystemTools() {
        for (Tool t : systemBeans) {
            ToolDefinition d = t.definition();
            repository.upsertSystemTool(d.name(), d.description(), d.parametersJson());
        }
    }

    @Override
    public List<Tool> enabledTools() {
        Map<String, Tool> beanByName = systemBeans.stream()
                .collect(Collectors.toMap(t -> t.definition().name(), Function.identity(), (a, b) -> a, HashMap::new));
        return repository.findEnabled().stream()
                .<Tool>map(row -> {
                    // 注意：不能用 getOrDefault(row.name(), httpTool(row))——默认值是急切求值的，
                    // 命中 Bean 时 httpTool 也会先执行并因 http_json=null 抛错（computeIfAbsent 才是 lazy，但这里显式判断更直白）
                    Tool bean = beanByName.get(row.name());
                    return bean != null ? bean : httpTool(row);
                })
                // 防御：schema 非对象的工具（如历史脏数据）会让上游报"参数有误"整单失败，
                // 一个坏工具不应毒化所有请求 —— 跳过它，其余工具照常可用
                .filter(tool -> {
                    boolean ok = isValidSchema(tool.definition().parametersJson());
                    if (!ok) {
                        log.warn("[tool-registry] 跳过参数定义非法的工具: {}", tool.definition().name());
                    }
                    return ok;
                })
                .toList();
    }

    /** 参数说明书必须是 JSON 对象（工具定义里的 parameters 位置只接受对象）。 */
    private boolean isValidSchema(String schemaJson) {
        try {
            return mapper.readTree(schemaJson).isObject();
        } catch (Exception e) {
            return false;
        }
    }

    /** 库里的 custom 行 → 运行时 HttpTool。行数据损坏视为配置错误，抛出并让调用方看到明确原因。 */
    private Tool httpTool(PostgresToolRepository.ToolRow row) {
        try {
            var cfg = mapper.readValue(row.httpJson(), HttpTool.HttpConfig.class);
            return new HttpTool(new ToolDefinition(row.name(), row.description(), row.schemaJson()), cfg, mapper);
        } catch (Exception e) {
            throw new IllegalStateException("自定义工具 " + row.name() + " 配置损坏（http_json 无法解析），请重新编辑", e);
        }
    }
}
