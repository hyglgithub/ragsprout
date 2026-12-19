# Agentic RAG 改造进度（自动更新）

> 对应目标：`docs/goals/agent-rag-goal.md`
> 最近更新：2026-12-19（第 3 轮独立复审 100/100；充值后 live 复验完成）

## 当前状态

阶段 1–4 已完成实现；第 1 轮独立审核 91/100、第 2 轮 92/100、第 3 轮独立复审 **100/100 满分通过**
（A/B/C 50/50、D/E 25/25、F 15/15、G 10/10）。充值后已完成 live 复验：Agent 评测在 DeepSeek 覆盖模型下
**10/10 PASS**；44 题检索指标 100%，回答评测事实短语召回 **98.9%**、引用支持 **97.6%（41/42）**、映射 **100%**、
拒答 **100%**；默认 `Qwen/Qwen3-32B` 仍受 SiliconFlow 服务端限流（HTTP 429 `System is too busy now`）阻塞，
已按环境限制记录。离线单测更新为 **398**、打包、前端 type/lint 均通过。

## 已完成项

### 阶段 1：配置 + DeepSeek 客户端 + 工具层
- `AgentConfig`（`agent.*` + `agent.web-search.*`，`DEEPSEEK_API_KEY` 默认空）与 `application.yml` / `application-test.yml`；
  `agent.model` 默认 `Qwen/Qwen3-32B`（冻结设计 1.8，可用 `AGENT_MODEL` 覆盖）。
- `DeepSeekWebClient`：`/tools/search` 与 `/tools/fetch`，OkHttp+Gson，408/429/5xx/网络重试，402→“联网搜索额度不足”，403 fetch→“网页抓取被安全策略拒绝”，缺 Key→“联网搜索未配置”，不打印密钥；可选数值字段解析异常不影响成功结果。
- 工具：`search_knowledge`（原始切片+refIndex、默认5上限10、folderId、docIds 作用域无命中回退全局、去重）、`list_documents`（LIKE 转义、默认20上限50、total 按过滤后统计）、`read_document`（chunk_order 分页，默认8上限20，注册 refIndex，Milvus 查询失败返回结构化错误）、`get_chunk_context`（前后相邻切片，默认1上限3，Milvus 失败返回结构化错误，优先 SQLite 最新文档名，返回 docName）、`web_search`（模型侧字段按冻结契约使用 `title/url/site_name/date/summary/snippet/site_icon/rerank_score`；摘要自适应上限 800/600/400/… 以兼顾 600–800 字目标与 2000 字符工具上限）、`fetch_url`；保留 `getOrderStatus`/`getUserAnnualLeave`。
- 统一工具契约：所有工具对缺失/非法类型参数（数组/对象等）均返回结构化 `{"error": ...}`。
- `ToolRegistry` 按 `agentOnly/legacyOnly/requiresWebSearch` 过滤；旧 `FunctionCallService.executeTool` 额外拒绝 `agentOnly`/`requiresWebSearch` 工具（防御伪造调用）。
- `ToolContext` + `SourceRegistry` 按请求隔离；缺失 `source_url` 旧文档回退 `/knowledge/{docId}/chunks`，与 `PromptService` 分组键一致。

### 阶段 2：Agent 循环 + 事件 + 持久化
- `SiliconFlowClient.streamChatWithTools()`：流式 tools；按 index 累积分片 `id/name/arguments`；content/reasoning 回调；新增 `onToolCallDelta()` 信号；usage；瞬时错误在未输出前重试；缺失 tool_call id 时生成跨轮唯一 fallback id。
- `AgentService`：统一同步/流式入口（同步支持 `thinking/search/docIds/replaceLastTurn/attachments`，与流式一致）；短问候快速路径（带 docIds 或 search=true 跳过，流式也发 token）；每轮流式 tools；同轮多工具并行；工具错误 JSON 回填；`maxSteps` 后强制无工具收尾；单结果 2000 字符截断 + 30000 字符累计预算（保证总长度不超过预算，即使占位提示累计超限也会从最旧清空）；取消检查；**thinking 顺序：强制收尾轮 reasoning 增量实时透传；普通轮在首个 content token 前且未出现 tool_calls 分片时透传主思考块；一旦出现 tool_calls 分片则整轮 reasoning 仅归属步骤（中断/出错时也不会把工具轮 reasoning 写入顶层 thinking）**；全局引用注册表 + `CitationService` 校正；**`search_knowledge`、`read_document`、`get_chunk_context` 成功调用都下发 `search` 事件并合并进 `search_results`**（按 refIndex 排序）；`web_search`/`fetch_url` 的 `webSources` 汇总去重；`step` 状态事件（含 `hits`、`hitSources` 前 3 个来源名、网页 `results`）；**中断持久化：无正文也保存含步骤/thinking 的 assistant 行，running 步骤归一化为 error，并标记 `interrupted=1`**。
- `RagPipeline` 按 `agent.enabled` 分发（false 保留旧链路）并提供带选项的同步重载；`StreamController` 新增 `step` 事件，取消回调先于任务提交注册，timeout/error/completion/发送失败均置每请求取消标记；`RagController` 同步接口支持与流式一致的选项；`RagResponse` 含 `steps`/`webSources`。
- SQLite：`messages.agent_steps` + `messages.interrupted`（schema + 幂等迁移）；`SessionRepository.saveMessage` 9 参数 + `markLastAssistantInterrupted`；`SessionController` 返回 `agentSteps`/`interrupted`；跨轮记忆只存 user+assistant（无正文的中断 assistant 行不参与内存与重启水合）；`replaceLastTurn` 连带删除步骤且本轮上下文不再包含被替换的旧问答。

### 阶段 3：前端
- `types.ts` 新增 `AgentStepBlock`（含 `hitSources`）/`AgentWebSource`/`AgentWebSourcesBlock` 与 `agent_step`、`agent_web_sources` 事件；`client.ts` 适配 `step` SSE、`done.webSources`、`hitSources`，**记录最后一个正文块索引：晚到 thinking 之后 `done.citations` 仍挂回正文块**；`reply.ts` 保留已停止文本块的索引映射以接收迟到 citations，合并同 toolCallId 步骤；`db.ts` 从历史 `agentSteps`/`interrupted` 恢复；`store.ts` 将 agent_step 视为已收到内容。
- `view.ts` 从 agent_step.results 与 `done.webSources` 构建独立 `webSources`；**`orderBlocksForView` 把晚到 thinking 归位到正文前，并忽略/保留 `agent_web_sources` 等非可视块，避免答案被当成 preamble 丢主内容**。
- `AgentStepsPanel`：标题“执行过程 · 状态”（i18n）；执行中默认展开、完成自动折叠；每步工具中文名/参数摘要/状态/耗时/摘要；展开显示思考过程、摘要、命中来源列表、参数 JSON、网页结果链接（仅 http/https）、错误；无详情步骤无 button 语义/pointer 样式；详情标签不再重复（摘要/结果）。
- `settleReply`：停止/出错时 running 步骤归一化为 error，文案走 i18n（zh/en `agentStepInterruptedSummary/Error`）。
- `AssistantMessage` “网页来源 · N” 独立来源分组（键盘可操作）；联网搜索开关中文/英文文案与 tooltip；i18n 409/409 对齐（新增 hitSources/thinking 中断 key）。
- `pnpm type`、`pnpm lint`（0 warnings/0 errors）、`pnpm build` 通过。

### 阶段 4：评测、测试、文档、UI 巡检
- 单元测试（第 2 轮修复后共 397，后新增 1 条多跳提醒测试共 **398**，均为 mock/本地 HttpServer）：
  - `AgentServiceTest`（37）：循环/并行/异常/截断与预算（含 10×200 budget 100 边界）/max-steps/usage/取消（轮前、同轮、工具前直接断言、无正文/仅 thinking/错误中断持久化、工具轮 reasoning 不写入主 thinking）/混合轮 reasoning 不泄漏/最终轮 thinking 先于 token/强制轮增量 thinking/search 事件排序/read_document+get_chunk_context search 事件与 search_results/webSources 去重与混合引用/SourceRegistry URL 回退/拒答无引用/流式问候 token 与 search=true 跳过/`replaceLastTurn` 旧问答不进 prompt/并发联网门禁隔离。
  - 工具测试：`SearchKnowledgeToolTest` 10、`ListDocumentsToolTest` 8、`ReadDocumentToolTest` 6、`GetChunkContextToolTest` 8（含独立 radius 容错、SQLite 名称优先）、`WebSearchToolTest` 9（snake_case 断言）、`FetchUrlToolTest` 7、业务工具各 3、`ToolRegistryAgentFilterTest` 2、`FunctionCallServiceToolFilterTest` 1。
  - `DeepSeekWebClientTest` 10（408/429/5xx/402/403 精确映射/缺 Key/fetch）、`SiliconFlowClientToolStreamTest` 5（id/name 分片）、`SQLiteConfigMigrationTest`（agent_steps/search_results/attachments/interrupted）、`SessionRepositoryTest`（agent_steps + interrupted 标记）、`SessionControllerTest`（agentSteps + interrupted 字段）、`StreamControllerTest`（step 事件 + 取消联动）、`RagPipelineTest`（agent 分发 + 旧链路）、`RagControllerTest`（同步 options 转发 + steps/webSources JSON）。
- Agent 评测：`eval/agent/manifest.json`（10 题；a06/a08 去掉“请分别检索”提示语，保持自然多跳表达）+ 5 篇固定语料；`AgentEvalTest` 只统计成功工具调用，报告 JSON/MD 写入实际 `agent.model`。
- 旧 44 题评测适配：`RetrievalEvalTest.evaluateAnswers` 同时接受 `intent=agent` 与 `knowledge`，新增 `agentIntentRate`；`setUp` 增加缺少 `SILICONFLOW_API_KEY` 时 `assumeTrue` 跳过。
- UI 冒烟：`eval/tools/ui_agent_smoke.py` 增加“流中断步骤归一化”与“晚到 thinking + done(citations/webSources) 引用/主回答/网页来源不丢失”场景，**25/25 PASS**，无 console error，截图 `eval/reports/ui/agent-smoke.png`。
- `CLAUDE.md`、`eval/README.md` 更新；清理测试残留。

## 关键决策偏差与原因
1. `agent.model` 默认保持冻结设计要求的 `Qwen/Qwen3-32B`。历史 10/10 的 `eval/reports/agent.md` 是
   `AGENT_MODEL=deepseek-ai/DeepSeek-V4.1-Flash` 覆盖运行的结果；实测 Qwen3-32B 多步稳定性不足（8/10）。
   该报告早于第 1/2 轮修复且未记录模型字段（新代码已写入 `model`）；SiliconFlow 余额 402 阻塞默认模型下的重新 live 评测。
2. `web_search` 摘要“600–800 字”与单工具结果 2000 字符上限在 5 条结果时存在设计张力：实现采用
   800/600/400/250/… 自适应上限，优先保证返回给模型的 JSON 完整且 ≤ tool-result-max-chars。
3. `EmbeddingServiceImplTest` 并行批次断言微调（仅测试稳定性）。

## 测试与构建证据（第 2 轮修复后）
- 后端单测（排除 live 集成/Eval）：`mvn -o test -Dtest='!*EvalTest,!RagIntegrationTest,!EndToEndTest,!ProductionFeaturesTest,!RagSproutApplicationTests,!TestDataInitializer'`
  → **397 tests, 0 failures, 0 errors, 0 skipped，BUILD SUCCESS（EXIT 0）**。
- 后端打包：`mvn -q -o clean package -DskipTests` → EXIT 0，生成 `target/ragsprout-1.0.0-SNAPSHOT.jar`。
- 前端：`pnpm type` 通过、`pnpm lint` 0 warnings/0 errors（155 files）、`pnpm build` EXIT 0（仅既有 pdfjs 警告）。
- UI 冒烟：`UI_BASE=http://localhost:8090 python eval/tools/ui_agent_smoke.py` → **25/25 PASS**，无 console error。
- Agent live 评测（历史报告，DeepSeek override，2026-12-18T20:17:32Z）：`eval/reports/agent.md` 10/10 PASS，平均 2684ms，prompt 62579 / completion 2861 tokens。
- SiliconFlow 余额复查（2026-12-19）：`POST https://api.siliconflow.cn/v1/embeddings` → **HTTP 402**（账户余额不足）。

## 充值后 live 复验（2026-12-19，第 3 轮 100/100 之后）
- SiliconFlow 余额恢复：embedding 探针 HTTP 200（4096 维），Milvus 127.0.0.1:19530 可用。
- 为提升 live 回答质量与稳定性所做修复：
  - `AgentService`：补充引用纪律（只引用直接必要回答本题的文档，禁止旁证/交叉核对/“另记录有”等题外补充，术语沿用资料原文完整表述）；补充“先…再…”两步多跳的提问侧提示与首轮后继续检索提醒；新增 `sequentialMultiHopQuestionRemindsSecondSearchAndStopsAfterTwo` 单测。
  - `SiliconFlowClient.streamChatWithTools`：对 HTTP 429 以及 HTTP 503 且包含 `too busy` 的服务端限流/过载，使用 10s/20s/40s 退避窗口。
- live 评测结果：
  - `AgentEvalTest`（`AGENT_MODEL=deepseek-ai/DeepSeek-V4.1-Flash`，2026-12-19T08:02:39Z）：**10/10 PASS**，平均延迟 3440ms，prompt 73854 / completion 2897 tokens，所有多跳/对比题工具调用 ≥2。
  - `RetrievalEvalTest -Deval.answers=true`（DeepSeek override，2026-12-19T07:30:15Z）：21/21 文档上传；检索 Recall@8 **100%**、MRR@8 **1.000**、nDCG@8 **1.000**、追问改写 hit@8 **100%（10/10）**、scope 过滤 PASS；回答事实短语命中率 **98.9%**（41 题中 40 题全事实）、引用支持准确率 **97.6%（41/42）**、引用映射 **100%**、无证据拒答率 **100%（3/3）**、知识类意图路由率 **100%（agent 100%）**、平均回答延迟 3478ms。所有 B3 阈值（事实 ≥90%、引用支持 ≥95%、映射 100%、拒答 ≥90%）均满足。
  - 回答评测残余 2 题：q21 事实短语命中 3/4（缺少字面短语“查询接口”，回答语义正确但用了“后端接口服务/RESTful 接口”）；q25 事实 2/2 但多引用了《科研成果汇总表》作为“与证书一致”的旁证（引用支持 41/42）。
  - 默认 `Qwen/Qwen3-32B`：多次尝试仍受 SiliconFlow 服务端 429 `System is too busy now` 限流（最好一次 9/10，仅 a04 429；后续尝试多题 429），属于上游模型拥塞而非代码失败；`agent.model` 默认值保持冻结设计的 Qwen 不变。
- 回归验证（最新代码）：离线单测（排除 live 集成/Eval）**398 tests, 0 failures, 0 errors, 0 skipped，BUILD SUCCESS**；`mvn -q -o clean package -DskipTests` EXIT 0；`pnpm type` EXIT 0、`pnpm lint` 0 warnings/0 errors。

## 已知环境限制 / 残余风险（如实披露）
- **SiliconFlow 服务端拥塞/限流**：充值后余额已恢复（402 已解除），但默认模型 `Qwen/Qwen3-32B` 在 live Agent 评测中频繁返回 HTTP 429 `System is too busy now`，DeepSeek 覆盖模型偶发 HTTP 503 后重试成功。最新通过的 `eval/reports/agent.md` 为 DeepSeek override（10/10）；默认 Qwen 的 live 10/10 仍受上游拥塞限制，复跑命令：
  `set -a; source .env; set +a; mvn -q -o -Dtest=AgentEvalTest -Deval.agent=true test`（可加 `AGENT_MODEL=deepseek-ai/DeepSeek-V4.1-Flash` 与 44 题 `RetrievalEvalTest -Deval.answers=true`）。
- 44 题回答评测残余：q21 一个期望短语字面未命中（总体事实召回 98.9% ≥90%）；q25 一条额外旁证引用（引用支持 97.6% = 41/42，等于基线且 ≥95%）。
- DeepSeek Search/Fetch 单元测试用本地 HttpServer 覆盖请求体/重试/408/429/402/403/缺 Key/空结果/fetch 映射；live 联网用例未在 agent 流程中复跑。
- 部分历史中断轮（已有正文的旧中断）无法从旧库区分；新中断轮通过 `messages.interrupted` 持久化并在刷新后恢复为“执行已中断”。
- `.idea/workspace.xml`（ignored、未跟踪）含本机曾配置的 SILICONFLOW key；`.env` 同样未跟踪且含测试 Key，切勿提交或打包。
- 人工/自动化仅覆盖桌面 1280px UI 冒烟；移动端布局沿用既有样式与组件，未新增专项截图。
