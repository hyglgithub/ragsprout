# RagSprout（知芽）

一个基于 Java 的 Agentic RAG 智能问答平台，支持文档上传、混合检索、多轮对话和工具调用。

> 用 Java 做 RAG，而不是 Python——因为大多数要落地 AI 应用的公司，技术栈是 Java。

> 自研 RAG 而非使用 Spring AI 或 LangChain4j——因为框架 API 稳定性不足、小版本易出破坏性变更且 RAG 与工具调用适配存在问题，开箱即用能力有限，而自研可实现完全可控、无升级负担与深度定制。


![前端页面图.png](前端页面图.png)

## 功能特性

- **混合检索**：BM25 关键词检索 + 向量语义检索，RRF 融合 + Reranker 精排
- **多轮对话记忆**：基于 Token 阈值的历史摘要 + 最近 N 轮保留策略
- **意图识别**：规则 + LLM 混合意图分类，支持知识检索、工具调用、闲聊、澄清四路路由
- **问题重写**：指代消解、上下文补全、口语化转标准句式
- **工具调用**：Function Calling 支持自定义工具扩展
- **结构化解析与感知分块**：Excel（xlsx/xls）/ CSV / TSV 按工作表解析为表格，长表按行切片并在每段重复标题与表头，超宽表按列分组并保留合法表头；DOCX 标题层级、列表（含继承列表样式）与表格转为 Markdown 后按小节切片；Markdown 按标题树分割并保留上下文前缀，围栏代码块内的 # 不误判为标题
- **图片理解（OCR）**：上传的图片经多模态模型（Qwen3-VL）识别场景描述与图中文字，转为可检索切片并参与问答引用；大图自动压缩后再识别
- **智能自动命名**：文件名是 `IMG_xxx`、`微信图片_xxx`、`新建 Microsoft Word 文档`、`未命名` 等默认名称时，按文档标题 / 工作表名 / Markdown 首标题 / 图片识别标题自动重命名
- **文档管理**：支持 PDF、Word、Excel、CSV、Markdown、纯文本（含 GBK 旧编码）、图片等格式上传，双栏分段浏览、搜索与编辑；支持文档重新索引与未索引提示
- **聊天附件**：对话中上传的文档自动进入知识库，并在本轮回答中优先检索这些附件
- **语音输入**：浏览器录音后经 SiliconFlow 语音识别转写为文字
- **SSE 流式输出**：打字机效果的实时回答，并记录每轮 Token 用量
- **深度思考**：Qwen3 思考模式，推理过程流式展示并可折叠
- **智能搜索**：直接检索知识库文档，命中结果以来源卡片展示，点击内联预览原文档
- **服务状态**：设置中查看应用、Milvus、SiliconFlow、SQLite、磁盘的实时健康状态

## 快速开始

### 环境要求

- Docker & Docker Compose
- [SiliconFlow API Key](https://cloud.siliconflow.cn/)

### 一键部署

```bash
# 1. 克隆项目
git clone https://github.com/hyglgithub/ragsprout.git
cd ragsprout

# 2. 设置环境变量
export SILICONFLOW_API_KEY=your-siliconflow-api-key

# 3. 启动所有服务
docker-compose up -d

# 4. 获取登录 Token（生产环境启用认证后需要）
docker exec ragsprout cat /app/data/auth-token.txt
```

启动完成后访问 http://localhost:8080 即可使用。首次访问时在登录页输入上一步获取的 Token。

### 本地前端开发

前端完整保留 DeepSeek 开源的 chat-demo 界面（MIT）与全部功能入口，只把数据层适配到本项目后端，使用 rspack + CSS Modules。

> 已接入：流式问答与引用、深度思考（Qwen3 推理过程）、智能搜索（知识库文档）、会话历史/重命名/删除/搜索、知识库管理与文档重新索引、Excel/CSV/DOCX 结构化切片、知识库图片 OCR 识别与自动命名、聊天附件上传并限定检索、语音输入（SiliconFlow ASR）、访问令牌、浏览器朗读、历史导出。
> 入口保留待后续接入：历史导入（当前版本已禁用并给出说明，导出可用）；聊天中的图片附件仅本地展示（可上传到知识库页面以获得 OCR 检索）。

```bash
cd frontend
pnpm install
pnpm dev      # http://localhost:8090，/api 代理到 localhost:8080
pnpm build    # 产物输出到 frontend/dist
pnpm type     # TypeScript 类型检查
pnpm lint     # oxlint
```

需要 Node.js 22+ 和 pnpm 9+。

### 环境变量

| 变量 | 必填 | 默认值 | 说明 |
|------|------|--------|------|
| `SILICONFLOW_API_KEY` | 是 | - | SiliconFlow API 密钥 |
| `MILVUS_URI` | 否 | `http://localhost:19530` | Milvus 连接地址 |

> **认证说明**：生产环境启用认证后，后端每次启动自动生成随机 Token 并打印到日志。首次访问时在登录页输入该 Token 即可。

### 管理界面

- **Attu (Milvus 管理)**: http://localhost:8000
- **Swagger API 文档**: http://localhost:8080/swagger-ui.html
- **健康检查**: http://localhost:8080/actuator/health

## 技术栈

| 层级 | 技术 |
|------|------|
| 后端 | Java 21, Spring Boot 3.2.5, OkHttp, Gson, Lombok |
| 前端 | React 18, TypeScript, rspack, CSS Modules, Zustand（基于 DeepSeek chat-demo 界面） |
| 向量数据库 | Milvus 2.6.6 (HNSW + BM25) |
| 存储 | SQLite (会话), 本地文件系统 (文件) |
| AI 服务 | SiliconFlow (Qwen 系列模型) |
| 部署 | Docker Compose |

## 架构

```
用户 → React SPA → Spring Boot API (SSE: thinking/search/step/token/done/error)
                        │
                        └── RagService（唯一门面，保留 Controller/SSE 契约）
                              └── Pi Agent 核心（PiAgentService → dev.pi.agent.AgentLoop）
                                    ├── 模型层 dev.pi.ai（OpenAI 兼容适配器 / SiliconFlow enable_thinking）
                                    ├── 原生工具 PiToolCatalog（PiTool = AgentTool + 元数据）
                                    │     ├── 知识库：search_knowledge / list_documents / read_document / get_chunk_context
                                    │     ├── 业务：getOrderStatus / getUserAnnualLeave
                                    │     ├── 联网：web_search / fetch_url（仅 search=true 可见）
                                    │     └── 系统：use_skill（模型自主加载技能）
                                    ├── 技能 PiSkillRegistry（classpath:pi/skills/*/SKILL.md）
                                    ├── Hooks：步数上限强制收尾 / 上下文预算 / 多跳提醒 / 工具错误标记
                                    └── 事件桥 + 持久化：step/search/token/thinking/done、引用归一化、SQLite
```

应用以 **Pi（vendored pi-agent-java 的 `AgentLoop` + `dev.pi.ai` 模型层）为唯一 Agent 核心**，模型自主决定工具调用、技能加载与多步执行；旧的手写 Agent 循环与意图分流链路（原 `AgentService`、`FunctionCallService`）已移除。

## 项目结构

```
ragsprout/
├── src/main/java/
│   ├── com/ragsprout/agent/                 # 应用外壳（Spring Boot）
│   │   ├── RagSproutApplication.java        # 启动入口
│   │   ├── api/                             # HTTP / SSE 接入层
│   │   │   ├── controller/                  #   RagController、StreamController、DocumentController…
│   │   │   ├── filter/                      #   鉴权与请求日志过滤器
│   │   │   ├── handler/                     #   GlobalExceptionHandler（统一异常）
│   │   │   └── health/                      #   Milvus / SiliconFlow 健康检查
│   │   ├── common/                          # 通用基础设施
│   │   │   ├── exception/                   #   RagException 业务异常体系
│   │   │   └── util/                        #   TextUtil 文本/历史格式化工具
│   │   ├── config/                          # @Configuration 与 @ConfigurationProperties
│   │   │                                    #   *Properties：Agent/ApiKey/AsyncUpload/Cors/FileStorage/
│   │   │                                    #   Memory/Milvus/Ocr/Rag/Rewrite/SiliconFlow/UrlImport
│   │   │                                    #   配置类：SQLiteConfig、SecurityConfig、WebConfig、
│   │   │                                    #   ActuatorConfig、OpenApiConfig、ChunkOrderBackfillConfig
│   │   ├── domain/                          # 领域模型：RagResponse、AgentStep、ChatMessage、Chunk、SearchHit…
│   │   ├── integration/                     # 外部服务客户端：MilvusVectorClient、SiliconFlowClient、DeepSeekWebClient
│   │   ├── repository/                      # SQLite 数据访问：Document/Session/FolderRepository
│   │   ├── core/                            # ★ Pi Agent 核心
│   │   │   ├── PiAgentService.java          #   请求编排、AgentLoop 配置与 hooks、事件桥、持久化
│   │   │   ├── PiAgentSupport.java          #   提示组装、截断/预算、参数摘要、持久化辅助
│   │   │   ├── SourceRegistry.java          #   每请求引用注册表
│   │   │   ├── ToolContext.java             #   每请求工具执行上下文
│   │   │   ├── tool/                        #   原生工具契约：PiTool、PiToolAdapter、PiToolCatalog、UseSkillTool
│   │   │   └── skill/                       #   技能加载：PiSkill、PiSkillRegistry
│   │   ├── service/                         # 领域服务（按业务能力分包）
│   │   │   ├── auth/                        #   AuthTokenService
│   │   │   ├── document/                    #   文档解析/分块/OCR/入库/异步任务
│   │   │   ├── embedding/                   #   向量化
│   │   │   ├── knowledge/                   #   知识库与检索编排
│   │   │   ├── memory/                      #   会话记忆与摘要压缩（SQLite）
│   │   │   ├── prompt/                      #   PromptService（系统提示基底）
│   │   │   ├── rag/                         #   RagService（Pi 门面）、CitationService（引用归一化）
│   │   │   ├── retrieval/                   #   MilvusService、HybridSearchService、RerankerService
│   │   │   └── rewrite/                     #   QueryRewriter
│   │   └── tool/                            # 领域工具 SPI：ToolHandler、ToolRegistry + 8 个工具实现
│   └── dev/pi/                              # vendored pi-agent-java（ai / agent / telemetry，来源见 third-party/）
├── src/main/resources/
│   ├── pi/skills/*/SKILL.md                 # 内置技能：knowledge-qa / business-data / comparison-multihop / web-research
│   ├── application*.yml                     # 配置（agent.model / max-steps / web-search 等）
│   ├── schema.sql / logback-spring.xml / ocr/
├── src/test/java/                           # 与主代码同包结构的单元测试 + eval + integration
├── frontend/                                # React 18 + rspack 前端
├── docs-site/                               # VitePress 文档站
├── docs/                                    # 设计/目标/质量文档（ARCHITECTURE.md 结构说明，EXTENDING.md 扩展指南）
├── third-party/pi-agent-java/               # 上游 LICENSE / NOTICE / 本地补丁记录
├── start.sh / Dockerfile / docker-compose.yml
└── pom.xml                                  # Java 21 + Spring Boot 3.2.5 + Jackson（pi-ai 依赖）
```

### 包名规范

- 根包 `com.ragsprout.agent`，按“职责分层 + 业务能力”组织：`api`（接入）、`core`（Pi Agent 核心）、`service.<能力>`（领域服务）、`tool`（领域工具 SPI）、`integration`（外部客户端）、`repository`（数据访问）、`domain`（模型）、`config`（配置）、`common`（通用设施）。
- 配置类后缀：`@ConfigurationProperties` 属性类统一命名 `XxxProperties`；`@Configuration` 装配/启动类统一命名 `XxxConfig`（`SQLiteConfig`、`WebConfig`、`ChunkOrderBackfillConfig` 等）。
- 基础设施实现以职责命名：`MilvusVectorClient`（Milvus 访问）、`RagService`（RAG 请求门面）、`PiAgentService` / `PiAgentSupport`（Pi 核心与辅助）。
- `dev/pi/**` 为 vendored 上游代码，保留上游包名，不并入 `com.ragsprout.agent`。

### 扩展方式

> 完整示例与字段说明见 [`docs/EXTENDING.md`](docs/EXTENDING.md)。工具与技能各只有一个扩展入口。

- **新增工具（唯一入口：`ToolHandler`）**：实现 `ToolHandler`（`getDefinition()` 返回 JSON-Schema、`execute(args, ToolContext)`、可覆写 `category()/readOnly()/requiresWebSearch()`）并标注 `@Component` 即可——`ToolRegistry` 自动收集全部 `ToolHandler` Bean，`PiToolCatalog/PiToolAdapter` 适配为 Pi 原生 `PiTool`（`dev.pi.agent.AgentTool` 元数据扩展）。无需手工注册，也不存在第二种工具注册方式。
- **新增技能（唯一位置：`src/main/resources/pi/skills/<name>/SKILL.md`）**：添加 frontmatter（`name`、`description`、可选 `auto-load`、`allowed-tools`）与正文，重新打包后生效；`auto-load: true` 直接拼入系统提示，其余进入技能目录由模型通过 `use_skill` 自主加载。不设外部目录入口。
- **模型/参数**：`SiliconFlowProperties` 管理 baseUrl/apiKey/maxTokens，`AgentProperties` 管理模型、步数、截断与预算；thinking 对应 `enable_thinking` 与 maxTokens 8192。
- **边界**：`dev/pi/**` 为上游 vendored 代码，仅在确有必要时做最小补丁并记录到 `third-party/pi-agent-java/NOTICE.md`；业务逻辑全部留在 `com.ragsprout.agent`。

## 文档

详细文档请访问 [RagSprout 文档站](https://hyglgithub.github.io/ragsprout/)。

## 开源协议

本项目基于 [MIT License](LICENSE) 开源。

## 贡献

欢迎贡献！请查看 [贡献指南](CONTRIBUTING.md)。
