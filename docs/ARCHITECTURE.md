# 后端架构与目录职责（Pi 核心）

> 更新：2026-12-19。旧的手写 `AgentService`、`FunctionCallService` 与 RagPipeline 意图分流链路已移除，
> Pi（vendored pi-agent-java 的 `dev.pi.agent.AgentLoop` + `dev.pi.ai`）是应用唯一的 Agent 执行核心。

## 1. 设计原则

1. **Agent 为核心**：请求进入后由 Pi AgentLoop 自主决定调用哪些工具、加载哪些技能、分几步执行；
   应用层只负责上下文准备、事件映射、持久化与协议适配。
2. **薄门面**：`RagService` 仅保留 `StreamCallback` 与 Controller 使用的重载，全部委派 `PiAgentService`。
3. **领域工具与运行时解耦**：领域工具实现 `ToolHandler`（Spring Bean + `ToolRegistry`），
   Pi 运行时通过 `PiToolCatalog`/`PiToolAdapter` 适配为原生 `PiTool`（`AgentTool` + 元数据）。
4. **技能即方法论**：RAG 检索、引用、多跳、业务查询、联网等 playbook 放在 `SKILL.md` 资源中，
   而非硬编码在超长系统提示；模型可通过 `use_skill` 自主加载。
5. **上游边界清晰**：`dev/pi/**` 是 vendored 的 pi-agent-java 源码；改动仅限最小本地补丁并登记在
   `third-party/pi-agent-java/NOTICE.md`。
6. **协议兼容**：SSE 事件 `thinking/search/step/token/done/error` 与响应结构 `RagResponse` 保持不变。

## 2. 分层与目录

包名规范：根包 `com.ragsprout.agent`，按“接入 → 核心 → 领域服务 → 基础设施 → 数据/模型/通用”分层，
领域服务内再按业务能力分包；`@ConfigurationProperties` 统一后缀 `Properties`，`@Configuration` 统一后缀 `Config`。

| 层 | 包 | 职责 |
|---|---|---|
| 启动 | `com.ragsprout.agent` | `RagSproutApplication` 启动入口 |
| 接入层 | `api.controller`、`api.filter`、`api.handler`、`api.health` | HTTP/SSE 入口、鉴权与日志过滤器、统一异常、健康检查 |
| Agent 核心 | `core`、`core.tool`、`core.skill` | `PiAgentService` 请求编排、AgentLoop hooks、事件桥、原生工具与技能、引用注册表与请求上下文 |
| 领域服务 | `service.auth`、`service.document`、`service.embedding`、`service.knowledge`、`service.memory`、`service.prompt`、`service.rag`、`service.retrieval`、`service.rewrite` | 认证、文档解析/OCR、向量化、知识库、会话记忆、提示基底、RAG 门面/引用归一化、混合检索/重排、查询重写 |
| 领域工具 | `tool` | `ToolHandler` SPI、`ToolRegistry` 与 8 个工具实现（知识库/业务/联网） |
| 基础设施 | `integration`、`repository` | `MilvusVectorClient`、`SiliconFlowClient`、`DeepSeekWebClient`；SQLite 仓储（Document/Session/Folder） |
| 模型与配置 | `domain`、`config`、`common` | 领域模型；`*Properties` + `SQLiteConfig`/`SecurityConfig`/`WebConfig`/`ActuatorConfig`/`OpenApiConfig`/`ChunkOrderBackfillConfig`；`RagException`、`TextUtil` |
| Pi 运行时 | `src/main/java/dev/pi/{ai,agent,telemetry}` | 上游 vendored：模型流适配器、AgentLoop、harness（skills/compaction/session）、遥测 |
| 资源 | `src/main/resources/pi/skills/` | 内置 `SKILL.md` 技能（knowledge-qa、business-data、comparison-multihop、web-research） |

## 3. Agent 核心关键类

- **`PiAgentService`**：一次请求的生命周期
  - 模型：`Model.builder(agentModel, ..., Models.API_OPENAI, "siliconflow", baseUrl).reasoning(true)`；
    thinking 时 `ThinkingLevel.MEDIUM` + maxTokens 8192，否则 `OFF` + 2048，temperature 0.1。
  - 工具：`PiToolCatalog.buildRequestTools(...)` + `UseSkillTool`；`requestStreamFn` 在 `search=false` 时从
    `Context.tools` 过滤联网工具（伪造调用仍由 `PiToolAdapter` 拦截为“联网搜索未开启”）。
  - Hooks：`prepareNextTurn`（maxSteps 后清空工具并注入强制收尾）、`transformContext`（多跳提醒 + 上下文预算）、
    `afterToolCall`（错误结果标记）、`shouldStopAfterTurn`（结束强制轮）。
  - `Bridge`：把 `AgentEvent` 映射为 `StreamCallback`（token/thinking/step/search/done/error），累积 usage、
    驱动 `SourceRegistry`/`CitationService` 与 SQLite 持久化（含中断恢复 `interrupted=1`）。
- **`PiAgentSupport`**：提示词组装（通用规范 + 技能）、参数摘要、工具结果截断/预算/enrich、会话与步骤持久化。
- **`SourceRegistry` / `ToolContext`**：每请求隔离的引用注册表与执行上下文。
- **`PiTool` / `PiToolAdapter` / `PiToolCatalog` / `UseSkillTool`**：原生工具契约（`PiTool extends AgentTool`）、适配、装配与技能加载；`ToolRegistry` 自动收集 `ToolHandler` Bean，`ToolHandler` 是唯一的业务工具扩展入口。详见 `docs/EXTENDING.md`。
- **`PiSkill` / `PiSkillRegistry`**：`SKILL.md` 发现与解析（唯一来源：`classpath*:pi/skills/*/SKILL.md`）、自动加载与目录生成。

## 4. 一次流式请求的数据流

```
POST /api/rag/stream
  → StreamController（SseEmitter、取消标志、事件序列化）
  → RagService.executeStreaming(...)（门面）
  → PiAgentService.runAgent(...)
       ├─ SessionMemoryService 历史/摘要 + 快捷问候
       ├─ 系统提示 = PromptService + 通用 Agent 规范 + 自动技能 + 技能目录 + 附件/摘要/历史
       ├─ PiSkillRegistry.autoLoadInstructions()/catalogPrompt(search)
       ├─ AgentLoopConfig + hooks + StreamFn（包 SiliconFlow 模型与 enable_thinking）
       ├─ AgentContext(tools = PiToolCatalog + UseSkillTool)
       └─ AgentLoop.agentLoop(...)
             ├─ 模型流（dev.pi.ai.OpenAiCompletions SSE）
             ├─ 工具并行执行（PiToolAdapter → ToolHandler）
             ├─ use_skill（PiSkillRegistry 返回技能指令）
             └─ AgentEvent → Bridge → StreamCallback（SSE）
  → finalizeAnswer：引用归一化 → RagResponse → onComplete(done) + SQLite 持久化
```

## 5. 测试布局

- 单元测试与主代码同包：
  - `core/PiAgentServiceTest`（37：流式/工具/取消/预算/技能/原生工具）
  - `core/skill/PiSkillRegistryTest`、`core/tool/PiToolCatalogTest`
  - `service/rag/RagServiceTest`（门面重载委派）、`service/rag/CitationNormalizationTest`
  - `dev/pi/ai/api/OpenAiCompletionsSiliconFlowTest`（`enable_thinking` 补丁）
- 集成与评测：`integration/`（真实服务冒烟）、`eval/`（管理/解析/性能/可靠性/检索/Agent 评测，`AgentEvalTest` 需 `-Deval.agent=true`）。
- 运行：`JAVA_HOME=jdk-21 mvn test`（先 `set -a; source .env; set +a` 注入 `SILICONFLOW_API_KEY`）。
