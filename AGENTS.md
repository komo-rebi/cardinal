# 02-java-agent · 项目须知（AI 必读）

手写最小 AI 多智能体框架（学习载体），Spring Boot 3 作 harness。需求与目标见 `docs/需求.md`（如有）。

## Java 版本与命令行构建（重要）

**本项目 = Java 17**（text block / record / switch 表达式）。

本机命令行默认的 `java` 是 JDK 8（系统 PATH 顺序导致），但 **mvn 看 JAVA_HOME**。
用户级 JAVA_HOME 已设为 17；若发现 mvn 报"未结束的字符串文字"，就是 JAVA_HOME 落回了 8，用下面前缀修复：

```bash
export JAVA_HOME='C:\Program Files\Microsoft\jdk-17.0.19.10-hotspot'
```

- 构建验证：`mvn compile`（勿用 `java -version` 判断环境，用 `mvn -version` 看 Maven 实际用的 Java）
- 运行：`mvn spring-boot:run`（.env 提供密钥等配置）
- JDK 资产：17 = `C:\Program Files\Microsoft\jdk-17.0.19.10-hotspot`；8 = `C:\Program Files\Eclipse Adoptium\jdk-8.0.492.9-hotspot`（老项目用；切换法详见知识库「本机JDK布局」）

## 架构约定

- DDD 分层：`chat` 上下文 domain/application/adapter + interfaces + 共享 infra；Jackson 只许出现在 adapter/llm，不渗入领域层
- 前端是 Vue 3（**无打包构建**：vendor 里的 vue.global.prod.js + 浏览器原生 ES Module）：`static/index.html` 只是壳，代码在 `static/app/`（`store.js` 全局状态 / `api.js` 接口出口 / `utils.js` / `components/`）；vendor 全本地化（vue/marked/purify/highlight）；AI 气泡 markdown 渲染走 v-md 指令（marked+DOMPurify）
  - 改前端后需**重启后端**（静态资源打进 classpath，改文件不热生效）
  - Vue 模板里只能访问组件实例属性：模块 import 的函数必须从 `setup()` 返回，否则点击静默失效
- 模型 id 与通道强绑定（智谱 coding 通道 = `glm-5.3-flash` 带点；火山 ark = `glm-5-3-flash-260828` 带横杠）：配错时上游报"The API key doesn't exist"，极具迷惑性；模型清单由后端 `/api/models` 声明，前端不硬编码
- 事件元数据（chat_message.params_json 里的 event）是历史遗留：会话内切换 agent 已移除（agent 创建时定型），历史 EVENT 行由 PostgresChatSessionRepository.loadNodes 读侧链穿透，不再产出节点
