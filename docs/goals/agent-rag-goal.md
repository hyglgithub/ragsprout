# GOAL：RagSprout 从 Chat RAG 改造为 Agentic RAG（100 分制自主迭代目标）

> 状态：已与用户逐轮确认设计，全部决策已冻结。执行者不得再向用户提问，按本文档实现、自测、
> 开独立审核子代理打分，未达 100/100 持续修复迭代，直到全部细项满分或记录明确阻塞项。
>
> 创建日期：2026-12-19
> 相关项目说明：先完整阅读仓库根目录 `CLAUDE.md`（架构、构建命令、编码约定）。

---

## 0. 任务一句话

把现在的"意图分流 + 单次检索 + 固定两轮工具调用"的 Chat RAG，改造成统一的 Agentic RAG：
一个多轮 agent loop 按需调用多种只读搜索/读取工具（知识库检索、文档浏览、切片上下文、业务工具、
联网搜索、网页抓取），流式输出最终回答与执行步骤，支持全局引用、步骤持久化、前端步骤展示。
用户已同意的全部细节见下文，不得擅自更改已冻结的决策。

---

## 1. 已冻结的设计决策（必须逐条实现）

### 1.1 目标与边界
- 覆盖多跳 / 对比 / 汇总类知识库问题，以及知识库 + 业务工具组合问题。
- 简单单跳问答质量不回归；现有 44 题检索/回答评测、拒答、引用映射不回归。
- 不做：表格/结构化数据专项查询工具（C 组）、web 搜索的多服务商实现（只做 DeepSeek）、
  在 agent 中支持图片多模态输入、重写知识库解析/切片逻辑。

### 1.2 架构
- 新增统一 `AgentService`（名字可调整，但职责统一）：同时服务 `POST /api/rag/stream`（SSE）
  与 `POST /api/rag/query`（同步，响应增加 `steps`）。
- 默认链路：所有非快速路径问题统一进 agent loop；不再由 `IntentClassifier` 区分 knowledge/tool。
  `IntentClassifier` 的 chitchat/clarification LLM 分类不再用于默认链路（旧链路保留在开关后）。
- 保留短问候规则快速路径（原 `CHITCHAT_KEYWORDS` 等短问候，可直接回复）；带 `docIds` 或
  `search=true` 时跳过快速路径，直接进 agent。
- 模糊问题由 agent 自行追问澄清（不设独立 clarification 路由）。
- `agent.enabled` 配置默认 `true`；为 `false` 时恢复当前旧链路（意图分流 + knowledge 单次检索 +
  `FunctionCallService` 固定两轮），用于回滚 / A/B，一个迭代周期内不删除旧代码。
- 请求字段保持兼容：`question`、`sessionId`、`thinking`、`search`、`docIds`、`replaceLastTurn`、
  `attachments`；现有 SSE 事件 `thinking`、`search`、`token`、`done`、`error` 保持兼容，
  新增 `step` 事件，`done` 增加 `webSources`；`RagResponse` 保留 `intent`（新链路填 `"agent"`），
  新增 `steps`（同步查询与 done 都有）。
- `search` 字段新语义 = **联网搜索开关**（前端原"智能搜索"文案改为"联网搜索"）：
  - `search=true`：向 agent 注册 `web_search` 与 `fetch_url` 两个工具，可联网搜索/抓取网页；
  - `search=false`：**一定不能联网** —— 工具定义中不包含 `web_search` 和 `fetch_url`，
    且工具执行层必须再次按请求拦截并拒绝伪造调用（返回错误，禁止外呼 DeepSeek），
    该门禁必须按请求隔离（并发请求互不影响，不得用全局可变状态）。
  - 知识库工具与业务工具不受 `search` 开关影响；`search=false` 时知识库检索命中照常下发
    `search` 事件与来源卡片。
- `docIds` 语义：作为附件作用域提示传给 agent；`search_knowledge` 先按 `docIds` 过滤检索，
  无命中时回退全局检索。

### 1.3 工具清单与契约（全部 `ToolHandler` + `ToolRegistry` 注册）
统一要求：参数用 Gson 解析；异常返回结构化 `{"error": "..."}`，不抛出中断循环；
单次工具结果超过 2000 字符截断；所有工具只读；日志不打印密钥。

1. **`search_knowledge`** 参数：`query`（必填）、`topK`（可选，默认 5、上限 10）、
   `folderId`（可选）、`docIds`（可选，默认取本次请求的附件作用域）。
   行为：走现有 `HybridSearchService`（改写可用原查询；返回原始切片，不再嵌套 LLM 总结/引用生成），
   返回 JSON 数组/对象含 `docId`、`docName`、`chunkId`、`score`、`content`、`sourceUrl`；
   命中按文档/切片去重；`docIds` 作用域无命中回退全局。
   旧 `SearchKnowledgeBaseTool`（内部 `executeWithoutTools` + LLM 总结）不再被默认 agent 链路使用。
2. **`list_documents`** 参数：`query`（可选，按文档标题模糊搜索，SQLite LIKE，必须转义通配符）、
   `folderId`（可选）、`limit`（可选，默认 20、上限 50）。
   返回文档摘要：`id`、`name`、`kind`/类型、`chunkCount`、`uploadTime`、`folderId`、
   `processStatus`（与 SQLite `documents` 现有字段对应）。
3. **`read_document`** 参数：`docId`（必填，校验安全字符 `[A-Za-z0-9_-]{1,64}`）、
   `offset`（可选，默认 0）、`limit`（可选，默认 8、上限 20）。
   行为：按 `chunk_order` 分页读取该文档切片，返回 `docId`、文档名、`totalChunks`、当前范围与切片文本列表；
   文档不存在返回 `{"error": ...}`。
4. **`get_chunk_context`** 参数：`chunkId`（必填）、`before`（可选，默认 1）、`after`（可选，默认 1，
   限制 before/after 各 ≤ 3）。
   行为：按 `chunk_order` 取该切片前后相邻切片，返回当前切片及相邻列表（含顺序、文本、id）；
   找不到返回 `{"error": ...}`。
5. **`getOrderStatus`、`getUserAnnualLeave`**：保留现有 mock 业务工具，注册到 agent 工具集。
6. **`web_search`**（仅 `search=true` 可注册与执行）：
   调 DeepSeek Search API：`POST {baseUrl}/tools/search`，默认 baseUrl `https://api.deepseek.com/v1`。
   请求体：`query`（agent 生成）、`count`（默认 5、上限 10）、`ori_question`（本轮用户原始问题）、
   `need_content=false`。
   返回给模型：每条的 `title`、`url`、`site_name`、`date`、`summary`（600–800 字，给模型读）、
   `rerank_score`（可附）；界面卡片用 `snippet`、`site_icon`；`results` 空返回空数组（不是错误）。
   错误处理：HTTP 408/429/5xx 网络错误重试（沿用现有重试风格，次数 ≤ 3，指数退避）；
   402 → 中文结构化错误"联网搜索额度不足"；其他 4xx 不重试；
   缺少 `DEEPSEEK_API_KEY` → 结构化错误"联网搜索未配置"，模型基于已有信息继续作答，不中断请求。
7. **`fetch_url`**（仅 `search=true` 可注册与执行）：
   调 DeepSeek Fetch API：`POST {baseUrl}/tools/fetch`，请求体 `{"url": "..."}`。
   本地先校验 URL 为 http/https 且有 host；返回 `title` 与正文 Markdown，正文截断约 4000 字符；
   错误返回结构化错误（区分未配置 Key、抓取失败等）。
   知识库的"导入 URL"仍使用本地 `UrlImportService`，不改动其行为。

> DeepSeek API 已实测可用（测试 Key 存于本地 `.env` 的 `DEEPSEEK_API_KEY`；`.env` 被 `.gitignore`
> 忽略且未跟踪）。参考文档：https://api-docs.deepseek.com/guides/search/ 、
> https://api-docs.deepseek.com/api/search/ 、https://api-docs.deepseek.com/api/fetch/
> **严禁把任何密钥写进源码、配置默认值、测试、日志、文档或提交到 git。**

### 1.4 Agent 循环与流式协议
- 每一轮都调用 LLM 并带上工具定义，流式请求；增量累积 `delta.tool_calls`
  （按 index 拼 `id` / `function.name` / `function.arguments` 分片）；解析 `reasoning_content` 与
  `content`；`stream_options.include_usage` 汇总所有轮次 token 写入 `done.usage`。
- 中间轮（有 `tool_calls`）：
  - 不向客户端下发正文 token；该轮 reasoning 记入对应步骤（折叠展示），不混入主思考块；
  - 并行执行该轮全部 `tool_calls`（工具只读，注意线程安全与结果顺序稳定）；
  - 每个工具结果以 `role=tool` + `tool_call_id` 回填到下一轮消息。
- 最终轮（无 `tool_calls`）：content token 实时透传 `token` 事件，reasoning 透传 `thinking`
  （当 `thinking=true` 开启 Qwen3 `enable_thinking` 时）；若某轮既输出正文又发起工具调用，
  已下发正文保留为回答前缀并继续执行工具（极少数情况）。
- 默认 `agent.model=Qwen/Qwen3-32B`（走 SiliconFlow，沿用 `SiliconFlowClient`，新增流式 tools 能力）；
  可配置，支持 `thinking` 开关。
- `agent.max-steps=6`（配置项）：达到上限后发起一次不带工具的最终生成（强制收尾）；
  确保不会无限循环；`max-steps` 含规划轮还是不含需在实现中定义清楚并测试。
- 单个工具执行失败只回填 `{"error": ...}` 给模型继续，不中断整个循环。
- 单次工具结果截断 2000 字符（`agent.tool-result-max-chars`）；累计工具上下文预算
  30000 字符（`agent.context-budget-chars`），超预算时按确定策略截断/提示（如优先保留最新结果、截断旧结果并加标记）。
- 取消：SSE `onTimeout/onError/onCompletion`（以及客户端断开导致发送失败）驱动每请求取消标记；
  每轮 LLM 调用前、每个工具执行前检查，已取消则停止后续轮次，不发起新的 LLM/工具调用；
  按中断流持久化已生成的部分回答与已完成步骤。
- 主思考块仅保留最终回答轮的 reasoning；中间轮 reasoning 归属步骤（折叠）。

### 1.5 引用与来源
- **全局来源注册表**（每请求一个）：所有步骤中知识库工具命中的切片按文档/切片去重累积；
  最终回答生成时向模型提供带编号 `[n]` 的文档来源（按文档分组，编号规则沿用现有 `PromptService`
  的文档分组思想），沿用现有引用校正逻辑（越界编号、引用支持度等）。
- `search` SSE 事件保持现有 `{query, results:[{docId, chunkId, name, sourceUrl, chunkText, score, uploadTime}]}`
  格式；知识库工具每次调用成功下发一条（无论 `search` 开关）；
  多次调用产生多条事件；现有前端"已检索 N 个文档"与来源卡片去重逻辑继续可用。
- 新增 `step` SSE 事件：包含 `stepIndex`、`toolCallId`、`tool`、`args`（参数摘要/全文）、
  `status`（`running` / `success` / `error`）、`summary`、命中/网页结果摘要、`error`、`durationMs` 等；
  状态流转 running → success/error；最终落库格式与 SSE 事件格式一致（前后端统一定义）。
- `done` 响应增加 `webSources`（去重后网页来源：`title`、`url`、`siteName`、`date`、`snippet`、
  `siteIcon` 等，来自 `web_search` 与 `fetch_url`）；网页来源与业务工具结果**不参与 `[n]` 知识库引用编号**；
  网页来源卡片可点击新窗口打开原文；`fetch_url` 成功调用也生成一条网页来源卡片。
- 同步 `/api/rag/query`：使用同一 agent 引擎，返回 `answer`、`citations`、`steps`、`webSources`、`intent: "agent"`。

### 1.6 持久化与会话记忆
- SQLite `messages` 新增 `agent_steps` TEXT 列：`schema.sql` 为新库加列，`SQLiteConfig` 为旧库做
  `ALTER TABLE` 迁移（幂等，参照现有迁移风格）。
  保存本轮步骤 JSON：工具名、参数（摘要/必要字段）、状态、耗时、命中数、错误、网页来源摘要等；
  **不保存完整长工具文本**（避免库膨胀）；步骤里的网页来源足够前端刷新后恢复网页来源卡片。
- 知识库合并命中继续复用 `search_results` 列，刷新后来源卡片恢复。
- `/api/rag/sessions/{sessionId}/messages`（`SessionRepository`）返回助手消息时带上步骤字段
  （字段名前后端统一，建议 `agentSteps` 或与现有消息字段风格一致），前端加载历史时恢复步骤区。
- 跨轮会话记忆（`SessionMemoryService` / `SummaryMemoryService` / 摘要）只保留用户问题 + 最终回答 +
  思考 + 摘要；**agent 中间工具消息不进入跨轮历史**；每轮 agent 上下文由历史 + 摘要 + 当前问题重新构建。
- `replaceLastTurn=true`：删除最近一轮（SQLite 消息与内存记忆）时包含该轮步骤；流中断时持久化
  用户问题、已生成的 partial answer/thinking 与已完成步骤（含 `agent_steps`），尽力而为不抛异常。

### 1.7 前端（React SPA under `frontend/`）
- 助手消息正文上方新增可折叠"执行过程"区：执行中默认展开，完成后自动折叠、可手动展开/收起；
  每步一行：工具中文名 + 参数摘要（如"搜索知识库：退货政策"、"读取文档：员工手册"、
  "联网搜索：xxx"、"抓取网页：xxx"）+ 状态（进行中/完成/失败）+ 耗时。
- 展开某步：参数全文、命中摘要（命中数/前几条来源名）、网页结果前几条（可点击）、或错误原因。
- 中间轮 reasoning 折叠在步骤内；最终轮思考仍走现有主思考块；来源区新增"网页来源"卡片分组
  （与知识库来源卡片区分样式/图标，点击新窗口打开），`fetch_url` 卡片也显示。
- 刷新页面后步骤区与网页来源从后端恢复；`replaceLastTurn`、停止生成、分支/编辑等现有聊天行为不破坏。
- 前端原"智能搜索"开关文案/提示改为"联网搜索"（中英文 i18n），请求仍发 `search` 字段。
- `frontend/src/services/api/client.ts` 扩展对 `step` 事件与 `done.webSources`、历史消息步骤字段的适配；
  沿用 chat-demo 的块结构（可合理扩展类型），不引入 Tailwind 或新重型依赖。
- 通过 `pnpm type`、`pnpm lint`、`pnpm build`；中英文 i18n key 对齐；深浅主题正常。

### 1.8 配置项（`@ConfigurationPropertiesScan` 自动注册，Lombok `@Data`）
新增 `agent.*`（例如 `AgentConfig` / `WebSearchConfig`）：
- `agent.enabled`（默认 `true`）
- `agent.model`（默认 `Qwen/Qwen3-32B`）
- `agent.max-steps`（默认 `6`）
- `agent.tool-result-max-chars`（默认 `2000`）
- `agent.context-budget-chars`（默认 `30000`）
- `agent.web-search.deepseek.base-url`（默认 `https://api.deepseek.com/v1`）
- `agent.web-search.deepseek.api-key`（`application.yml` 写 `${DEEPSEEK_API_KEY:}`，默认空）
- `agent.web-search.timeout-ms`（默认 `10000`）
- `agent.web-search.default-count`（默认 `5`）
- `agent.web-search.max-count`（默认 `10`）
- `agent.web-search.max-content-chars`（默认 `4000`，可选但建议）
- `application-test.yml` 若无 Key 时确保测试不因空 Key 失败（mock / skip）。
- 在 `CLAUDE.md` 中更新架构与配置说明（新链路、工具、事件、持久化、配置项）。

### 1.9 测试与评测
- 新增/扩展单元测试（Mock `SiliconFlowClient` / DeepSeek 客户端或 HTTP，不依赖真实外网）：
  - 多步循环：单步直接回答、先工具后回答、多轮多工具、max-steps 强制收尾；
  - 同轮多个 `tool_call` 并行执行且结果按 tool_call_id 正确回填；
  - 工具异常/参数非法 → `{"error": ...}` 回填且循环继续；
  - 流式 tool_calls 分片累积解析（id/name/arguments 分片、thinking、usage 汇总）；
  - 结果截断 2000 字符与 30000 字符累计预算行为；
  - 全局引用注册表去重/编号/引用校正不回归；
  - 取消标记在轮次/工具前生效；
  - 联网门禁：`search=false` 时工具定义不含 web_search/fetch_url，且直接执行这两个工具被拒绝、无外呼；
    并发上下文下请求隔离；
  - DeepSeek 客户端：请求体字段、返回映射、402/空结果/缺 Key/重试（mock）、fetch_url 截断；
  - 各知识库工具契约（分页、上限、docIds 回退、chunk_order 顺序、LIKE 转义等）；
  - 持久化：`agent_steps` 迁移/读写、replaceLastTurn、刷新恢复字段；
  - 现有测试适配（`RagPipelineTest`、`StreamControllerTest`、`RagControllerTest`、citation 测试、
    `RagIntegrationTest`、`EndToEndTest` 等按新语义更新或保持 `agent.enabled=false` 旧链路测试）。
- Agent 评测：在 `eval/` 现有评测体系（参考 `docs/quality/kb-scorecard.md`、`src/test/java/com/ragsprout/agent/eval/*`、
  `eval/tools/*.py`、`eval/local/` gitignored 语料）中新增 agent 评测清单与测试（如 `AgentEvalTest` +
  manifest 扩展）：约 8–10 道多跳/对比/汇总/跨源问题 + 2–3 道知识库与业务工具组合题，
  断言多跳题工具调用 ≥2 次、期望事实命中、引用映射正确；原 44 题单跳/拒答/引用评测不回归
  （若其断言 `intent=="knowledge"` 需适配新语义）；记录延迟不设硬门槛；
  live 测试缺 Key（SILICONFLOW_API_KEY / DEEPSEEK_API_KEY）时 `assumeTrue` 优雅跳过。
- 后端：`mvn test` 通过（若因环境无外网/无 Key 有 live 测试被跳过，需在报告中明确列出并说明原因，
  不得有非预期失败）；`mvn clean package -DskipTests` 可构建。

---

## 2. 100 分验收评分卡（审核子代理逐项打分；每项必须"满分"才算 100）

> 评分规则：每项按 0 或满分计（或按细项比例，由审核者说明依据）；只有每个细项都达到"满分标准"并附带
> 可复现证据（命令输出 / 测试报告 / 代码 `file:line` / 页面/构建输出）才计满分。发现任何 FAIL 或
> 明显缺口都必须修复并重新审核。

### A. Agent 核心引擎与路由（20 分）
| 编号 | 分值 | 满分标准 |
|---|---|---|
| A1 | 4 | `AgentService` 统一驱动 `/api/rag/stream` 与 `/api/rag/query`；默认不再用 knowledge/tool 意图分流；同步响应与 done 含 `steps`，`intent` 新链路为 `"agent"`；请求/响应字段向后兼容。 |
| A2 | 3 | `agent.enabled` 默认 true 走新链路；false 时旧意图分流 + `FunctionCallService` 链路仍可运行（有测试覆盖）。 |
| A3 | 3 | 短问候规则快速路径保留；带 `docIds` 或 `search=true` 跳过快速路径直接进 agent；模糊问题由 agent 自行追问。 |
| A4 | 6 | 每轮流式带 tools，正确累积分片 `delta.tool_calls`；工具轮不输出正文、最终轮 token/thinking 实时透传；同轮多工具并行执行且按 `tool_call_id` 回填；工具异常回填 error JSON；max-steps 到达后强制无工具最终生成；结果截断 2000 字符与累计预算 30000 字符生效；使用量跨轮汇总。 |
| A5 | 2 | SSE 取消（onTimeout/onError/onCompletion/发送失败）驱动每请求取消标记，每轮 LLM/工具前检查；中断时持久化部分回答与已完成步骤。 |
| A6 | 2 | `agent.*` 与 DeepSeek web search 配置齐全、默认值符合 1.8；`@ConfigurationProperties` 自动注册；`application.yml` 使用 `${DEEPSEEK_API_KEY:}` 空默认。 |

### B. 工具层（20 分）
| 编号 | 分值 | 满分标准 |
|---|---|---|
| B1 | 4 | `search_knowledge` 契约完整：原始切片（docId/docName/chunkId/score/content/sourceUrl）、默认 5 上限 10、folderId 支持、docIds 作用域无命中回退全局、无嵌套 LLM 总结、去重；旧嵌套 RAG 工具不再用于默认链路。 |
| B2 | 3 | `list_documents`：标题 LIKE 搜索（通配符转义）、folderId 过滤、limit 默认 20 上限 50、返回约定摘要字段。 |
| B3 | 3 | `read_document`：docId 安全校验、按 `chunk_order` 分页（默认 8 上限 20）、返回 totalChunks 与元信息、不存在返回结构化错误。 |
| B4 | 2 | `get_chunk_context`：按 `chunk_order` 取前后相邻切片（默认各 1、上限各 3）、越界安全、找不到返回结构化错误。 |
| B5 | 2 | `getOrderStatus`、`getUserAnnualLeave` 保留并注册可用。 |
| B6 | 4 | `web_search` 完整对接 DeepSeek `/v1/tools/search`：参数 query/count/ori_question/need_content=false；返回字段映射正确；空结果空数组；402→额度不足；缺 Key→"联网搜索未配置"结构化错误；408/429/5xx 重试有测试。 |
| B7 | 2 | `fetch_url` 对接 DeepSeek `/v1/tools/fetch`：http/https 校验、正文约 4000 字符截断、错误结构化、缺 Key 处理。 |

### C. 联网门禁与安全（10 分）
| 编号 | 分值 | 满分标准 |
|---|---|---|
| C1 | 4 | `search=true` 才注册 `web_search` + `fetch_url`；`search=false` 时定义不含二者且执行层按请求拦截拒绝（无外呼）；门禁按请求隔离（并发测试验证）。 |
| C2 | 2 | 前端开关文案/i18n 改为"联网搜索"（中英文），仍发送 `search` 字段；提示语义一致。 |
| C3 | 2 | 密钥仅来自环境/`.env`（`DEEPSEEK_API_KEY`）；`.env` 未被跟踪/暂存；仓库与日志/测试/文档中无任何真实密钥。 |
| C4 | 2 | DeepSeek 客户端独立封装、OkHttp+Gson、超时 10s 可配、重试策略符合约定；无 Key 时测试不失败。 |

### D. 引用、来源与 SSE 协议（15 分）
| 编号 | 分值 | 满分标准 |
|---|---|---|
| D1 | 4 | 全局引用注册表：跨步骤知识库命中按文档/切片去重累积编号，最终生成注入带编号来源，沿用引用校正；有测试覆盖多步引用。 |
| D2 | 3 | `search` 事件保持原格式，每次知识库工具调用下发一条（无论 search 开关），多次检索事件与来源卡片去重正确。 |
| D3 | 4 | 新增 `step` 事件含约定字段与 running→success/error 状态流转；`done` 增加 `webSources`；前后端字段一致并持久化。 |
| D4 | 2 | 网页结果与业务工具不进入 `[n]` 知识库引用；网页来源去重、含约定字段、`fetch_url` 成功也生成卡片。 |
| D5 | 2 | 同步 `/api/rag/query` 返回等价结果（含 `steps`/`webSources`）；`thinking`/`search`/`docIds`/`replaceLastTurn`/`attachments` 兼容。 |

### E. 持久化与会话（10 分）
| 编号 | 分值 | 满分标准 |
|---|---|---|
| E1 | 4 | `messages.agent_steps` 新库 schema + 旧库幂等迁移；步骤持久化不含完整长工具文本；`/api/rag/sessions/{id}/messages` 返回步骤字段且前端刷新可恢复。 |
| E2 | 2 | 知识库合并命中复用 `search_results`，刷新后来源卡片恢复。 |
| E3 | 2 | 跨轮会话记忆只存 user 问题 + 最终回答 + 思考 + 摘要，工具中间消息不入历史；每轮 agent 上下文由历史+摘要+当前问题构建。 |
| E4 | 2 | `replaceLastTurn` 连同步骤删除；流中断持久化部分回答/思考与已完成步骤；SessionMemoryService 同步一致。 |

### F. 前端（15 分）
| 编号 | 分值 | 满分标准 |
|---|---|---|
| F1 | 4 | 助手消息上方可折叠"执行过程"区：执行中默认展开、完成后自动折叠可展开；每步显示工具中文名 + 参数摘要 + 状态 + 耗时。 |
| F2 | 3 | 步骤展开显示参数全文、命中摘要/前几条或错误；中间轮 reasoning 在步骤内折叠，最终思考仍进主思考块。 |
| F3 | 3 | 来源区"网页来源"卡片分组（区别于知识库卡片，可点击新窗口打开，含 fetch_url 卡片）；多次 search 事件来源展示与去重正常。 |
| F4 | 3 | 刷新后步骤与网页来源从后端恢复；`pnpm type`、`pnpm lint`、`pnpm build` 全部通过（含输出证据）。 |
| F5 | 2 | 中英文 i18n 对齐、深浅主题样式正常；附件/深度思考/停止生成/重新生成/编辑等现有聊天行为不破坏（手动或 Playwright 巡检证据）。 |

### G. 测试、评测与工程质量（10 分）
| 编号 | 分值 | 满分标准 |
|---|---|---|
| G1 | 4 | 1.9 所列单元测试全部实现并通过（循环、并行、异常、截断、引用、取消、联网门禁、DeepSeek 客户端、工具、持久化），使用 mock 不依赖外网。 |
| G2 | 4 | Agent 评测清单（8–10 多跳等 + 2–3 工具组合）与测试实现；多跳工具调用 ≥2、事实命中、引用映射断言通过；原 44 题单跳/拒答/引用评测不回归（有运行报告证据，live 缺 Key 项明确标注跳过且提供 mock/单测证据）；记录延迟。 |
| G3 | 2 | 代码符合项目约定（Lombok、Gson、构造器注入、异常模型/全局处理器）；`mvn test` 无非预期失败；`mvn clean package -DskipTests` 通过；`CLAUDE.md` 更新到位。 |

---

## 3. 自主迭代与独立审核协议（必须严格执行）

1. **阶段实现**（建议顺序，可按依赖调整）：
   - 阶段 1：配置 + DeepSeek Search/Fetch 客户端 + 工具层（知识库 3 个新工具 + web_search/fetch_url + 门禁上下文）+ 单元测试。
   - 阶段 2：`SiliconFlowClient` 流式 tools 能力 + `AgentService` 循环（并行工具、截断、取消、max-steps、全局引用注册表）+ 旧链路开关 + 同步/流式接入 + 事件与持久化 + 单元测试。
   - 阶段 3：前端事件适配、步骤区 UI、网页来源卡片、联网搜索文案、历史恢复、i18n 与样式。
   - 阶段 4：Agent 评测清单与测试、回归修复、`CLAUDE.md` 更新、构建与全量测试。
2. **每阶段完成后自测**：运行相关单测/构建；把进度、已完成项、已知缺口、命令输出摘要写入
   `docs/goals/agent-rag-progress.md`（每次覆盖为最新状态，便于中断后恢复）。
3. **自评**：按第 2 节评分卡逐项自评并给出证据路径。
4. **独立审核（必须开子代理）**：完成实现后，主执行者必须启动多个独立审核子代理（至少覆盖：
   - 后端 agent 循环/工具/DeepSeek 客户端/门禁与安全；
   - 引用/事件协议/持久化/会话/取消；
   - 前端 UI/交互/构建/i18n；
   - 测试与评测/回归/文档/构建。
   审核子代理必须**自己读代码、自己跑相关测试/构建命令**，以对抗性视角找缺陷，逐项按评分卡打分
   （PASS/FAIL + 证据 + file:line + 复现方式），给出总分与全部问题清单。主执行者不得暗示审核者
   "已实现"，不得只转述自评结论。
5. **修复循环**：主执行者修复所有 FAIL 与严重问题 → 重跑测试 → 再次自评 → 再次启动独立审核子代理
   （可复用新子代理避免锚定）→ 直到审核子代理给出 **100/100**（所有细项满分且证据齐全）。
   每次循环把问题清单、修复内容、复审分数追加记录到 `docs/goals/agent-rag-audit-report.md`。
6. **终止条件**：审核 100/100；或遇到无法自行解决的环境阻塞（如缺少真实 API Key 无法跑 live 评测，
   但必须有 mock/单测证据并记录）；不得因"时间不够/大体完成"自行降低标准或跳过审核。最终在报告中
   给出最终评分卡、测试与构建命令结果、变更文件清单、残余风险与后续建议。

---

## 4. 环境与工程约束

- 工作目录：`E:\idea_workspace\wok-rag-agent`；Windows 11 + Git Bash；Java 17 + Maven；Node/pnpm（frontend/）。
- 构建/测试命令（见 `CLAUDE.md`）：
  - `mvn test`、`mvn test -Dtest=ClassName`、`mvn clean package -DskipTests`
  - `cd frontend && pnpm type && pnpm lint && pnpm build`
- 集成测试在 `test` profile 下运行（SQLite `target/ragsprout-test.db`、storage `target/test-data/`、
  Milvus 集合 `customer_service_chunks_test`），不要触碰真实数据库/集合。
- 依赖尽量复用现有：OkHttp、Gson、Lombok、Spring Boot 3.2.5、React 18/Zustand/rspack；
  不引入新重型依赖。JSON 序列化继续使用 Gson（非 Jackson）。
- **Git 约束**：仓库当前已有大量用户未提交改动，**不要 revert/覆盖无关文件**；
  **不要 git commit / git push**（用户未要求）；绝不把 `.env` 加入暂存区；提交/暂存前检查 secret。
  `.env` 已在 `.gitignore` 中且未跟踪，可读取其中 `SILICONFLOW_API_KEY` / `DEEPSEEK_API_KEY` 运行 live 测试，
  但任何输出、代码、测试、文档都不得包含密钥原文。
- **禁止执行**：删除用户数据/真实 Milvus 集合/真实 SQLite 数据；修改与任务无关功能；引入外发用户数据的逻辑。
- 所有实现遵循项目已有代码风格：Lombok `@Data` / `@RequiredArgsConstructor` / `@Slf4j`；构造器注入；
  `RagException` 类型体系与 `GlobalExceptionHandler`；中文/英文均与现有风格一致。
- 关键现有文件参考：
  - 后端：`src/main/java/com/ragsprout/agent/service/rag/RagPipeline.java`、
    `service/intent/IntentClassifier.java`、`service/tool/*`、`service/retrieval/HybridSearchService.java`、
    `service/retrieval/MilvusService.java`、`service/generation/PromptService.java`、
    `client/SiliconFlowClient.java`、`controller/StreamController.java`、`controller/RagController.java`、
    `repository/SessionRepository.java`、`repository/DocumentRepository.java`、
    `config/SQLiteConfig.java`、`resources/schema.sql`、`resources/application.yml`。
  - 前端：`frontend/src/services/api/client.ts`、`services/chat/store.ts`、`services/chat/reply.ts`、
    `services/chat/db.ts`、`components/chatInput/*`、`components/messages/*`、`components/search/*`、
    `i18n/zh.ts`、`i18n/en.ts`。
  - 评测：`src/test/java/com/ragsprout/agent/eval/*`、`eval/tools/*.py`、`docs/quality/kb-scorecard.md`。
- 若发现本文档未覆盖但必须决定的实现细节，按项目现有模式做最小、可测试、可解释的合理默认，
  并记录在 progress 报告中，不得偏离已冻结决策。

---

## 5. 最终交付物

1. 全部代码改动（后端 + 前端 + 配置 + `CLAUDE.md`）。
2. 单元测试与 agent 评测清单/测试、可复现报告（如 `eval/reports/` 下 agent 报告）。
3. `docs/goals/agent-rag-progress.md`（最新进度，覆盖式更新）。
4. `docs/goals/agent-rag-audit-report.md`（自评 + 每轮独立审核子代理评分、问题、修复、最终 100/100 结论与证据）。
5. 最终答复摘要：最终得分、测试/构建命令结果、关键文件、残余风险/阻塞。
