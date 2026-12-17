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
| 后端 | Java 17, Spring Boot 3.2.5, OkHttp, Gson, Lombok |
| 前端 | React 18, TypeScript, rspack, CSS Modules, Zustand（基于 DeepSeek chat-demo 界面） |
| 向量数据库 | Milvus 2.6.6 (HNSW + BM25) |
| 存储 | SQLite (会话), 本地文件系统 (文件) |
| AI 服务 | SiliconFlow (Qwen 系列模型) |
| 部署 | Docker Compose |

## 架构

```
用户 → React SPA → Spring Boot API
                        ├── 意图识别 → 路由调度（带附件时直接走知识路径并限定附件文档）
                        ├── 知识路径: 问题重写 → Embedding → 混合检索 → Rerank → LLM 生成
                        ├── 工具路径: Function Calling → 工具执行 → LLM 生成
                        ├── 闲聊路径: 直接回复
                        └── 澄清路径: 引导式回复
```

## 项目结构

```
ragsprout/
├── src/                                    # 后端 (Spring Boot)
│   ├── main/java/com/ragsprout/agent/
│   │   ├── client/                         # 外部服务客户端
│   │   │   ├── MilvusClientWrapper.java    # Milvus 向量数据库客户端
│   │   │   └── SiliconFlowClient.java      # SiliconFlow API 客户端
│   │   ├── config/                         # 配置类
│   │   │   ├── ApiKeyConfig.java           # 认证开关
│   │   │   ├── MilvusConfig.java           # Milvus 连接配置
│   │   │   ├── RagConfig.java              # RAG 参数配置
│   │   │   ├── SiliconFlowConfig.java      # 模型 & API 配置
│   │   │   └── ...                         # 其他配置 (CORS, 日志, 存储等)
│   │   ├── controller/                     # API 控制器
│   │   │   ├── AuthController.java         # 认证接口 (/api/auth/*)
│   │   │   ├── DocumentController.java     # 文档管理 (/api/documents/*)
│   │   │   ├── RagController.java          # 同步问答 (/api/rag/query)
│   │   │   ├── StreamController.java       # 流式问答 (/api/rag/stream)
│   │   │   └── SessionController.java      # 会话管理 (/api/sessions/*)
│   │   ├── filter/                         # Servlet 过滤器
│   │   │   ├── ApiKeyAuthFilter.java       # API Key 认证过滤器
│   │   │   └── RequestLoggingFilter.java   # 请求日志 & Correlation-Id
│   │   ├── health/                         # 健康检查
│   │   │   ├── MilvusHealthIndicator.java
│   │   │   └── SiliconFlowHealthIndicator.java
│   │   ├── model/                          # 数据模型
│   │   ├── repository/                     # SQLite 数据访问
│   │   ├── service/                        # 业务逻辑
│   │   │   ├── rag/RagPipeline.java        # RAG 核心流水线
│   │   │   ├── intent/IntentClassifier.java # 意图分类
│   │   │   ├── rewrite/QueryRewriter.java  # 问题重写
│   │   │   ├── embedding/                  # 向量化服务
│   │   │   ├── retrieval/                  # 混合检索 (dense + BM25 + RRF)
│   │   │   ├── generation/                 # LLM 生成
│   │   │   ├── memory/                     # 会话记忆 & 摘要压缩
│   │   │   ├── tool/                       # 工具调用 (Function Calling)
│   │   │   └── document/                   # 文档解析 & 分块（Excel/CSV/DOCX 结构化、图片识别、自动命名）
│   │   └── util/
│   │       └── TextUtil.java               # 文本分块 (Markdown 标题/表格感知、递归)
│   └── main/resources/
│       ├── application.yml                 # 默认配置
│       ├── application-dev.yml             # 开发环境配置
│       ├── application-prod.yml            # 生产环境配置
│       └── logback-spring.xml              # 日志配置
│
├── frontend/                               # 前端 (React 18 + rspack + CSS Modules)
│   ├── src/
│   │   ├── app/                            # 应用壳、主题、移动端适配
│   │   ├── components/
│   │   │   ├── auth/                       # 访问令牌登录
│   │   │   ├── chatInput/                  # 输入框、附件、语音、思考/搜索开关
│   │   │   ├── files/                      # 附件卡片与预览
│   │   │   ├── knowledge/                  # 知识库文档列表、独立双栏分段管理器
│   │   │   ├── markdown/                   # Markdown / 代码高亮 / 公式 / 图表
│   │   │   ├── messages/                   # 消息列表、分支切换、朗读、重新生成
│   │   │   ├── search/                     # 引用角标、悬浮来源卡片
│   │   │   ├── session/                    # 会话页 / 欢迎页
│   │   │   ├── settings/                   # 主题、语言、音色、数据管理、服务状态
│   │   │   ├── sider/                      # 会话侧边栏
│   │   │   └── base/                       # 基础组件
│   │   ├── i18n/                           # 中英文文案
│   │   ├── services/
│   │   │   ├── api/                        # 请求封装、SSE 事件适配、文档接口
│   │   │   ├── auth.ts                     # 启动鉴权与登录
│   │   │   ├── chat/store.ts               # 会话、流式、分支与草稿状态
│   │   │   ├── chat/db.ts                  # 后端会话读写 + 本地附件原件
│   │   │   ├── speech/readAloud.ts         # 浏览器朗读
│   │   │   └── settings.ts                 # localStorage 设置
│   │   └── utils/                          # 工具函数
│   └── rspack.config.ts                    # rspack 构建与开发代理配置
│
├── docs-site/                              # 文档站 (VitePress)
│   ├── guide/
│   │   ├── quick-start.md                  # 快速开始
│   │   ├── deployment.md                   # 部署指南
│   │   ├── configuration.md                # 配置说明
│   │   └── architecture.md                 # 架构说明
│   └── api/
│       └── endpoints.md                    # API 接口文档
│
├── docker-compose.yml                      # 服务编排 (Milvus + App)
├── Dockerfile                              # 多阶段构建
└── pom.xml                                 # Maven 依赖
```

## 文档

详细文档请访问 [RagSprout 文档站](https://hyglgithub.github.io/ragsprout/)。

## 开源协议

本项目基于 [MIT License](LICENSE) 开源。

## 贡献

欢迎贡献！请查看 [贡献指南](CONTRIBUTING.md)。
