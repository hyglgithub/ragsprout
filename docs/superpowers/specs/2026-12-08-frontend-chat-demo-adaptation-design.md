# 基于 DeepSeek chat-demo 的前端适配设计

日期：2026-12-08
状态：已实施（2026-12-08 按用户反馈恢复 chat-demo 原界面，改为后端适配界面）

## 背景

现有 `frontend/` 是 Vite + Tailwind + shadcn 的自研界面，功能完整但视觉表现一般。
DeepSeek 开源了 [chat-demo](https://github.com/deepseek-ai/chat-demo)（MIT），其聊天界面、
Markdown 渲染、主题与移动端布局更成熟。本设计直接复用该项目的 UI 与渲染能力，替换
RagSprout 的原前端，并把数据层适配到本项目后端。

## 目标

- 保留 chat-demo 的视觉、交互、深浅主题、中英文和移动端布局。
- 聊天走本项目 `POST /api/rag/stream`（SSE：`token` / `done` / `error`），展示引用来源。
- 会话列表、历史消息、重命名、删除对接后端 SQLite。
- 知识库文档的上传、列表、分段查看、删除对接 `/api/documents`。
- 生产环境访问令牌鉴权对接 `/api/auth/*`，开发环境自动跳过。
- 构建与部署沿用现有 Dockerfile / Spring Boot 静态资源方式。

## 界面策略（完整保留原界面，适配后端）

用户要求保留 chat-demo 的全部功能入口，通过调整后端与数据层来适配，而不是删按钮。
因此本轮按以下原则处理：

- **完整保留**：输入框、深度思考/智能搜索开关、语音输入、附件、朗读、复制、重新生成、
  编辑提问、分支切换、继续生成、历史导入/导出、位置与音色设置等入口全部保留。
- **已接入后端**：流式问答、引用、深度思考（Qwen3 `enable_thinking`）、
  智能搜索（知识库文档命中 + 来源卡片面板）、会话列表/历史/重命名/删除、
  知识库管理、访问令牌、历史导出、浏览器朗读。
- **入口保留、待后续接入**：语音识别（后端无 ASR 接口）、附件内容（本地登记，
  不进入 RAG 请求）、历史导入（点击提示暂不支持，导出正常）。后续只需补后端接口，
  无需再改界面。

## 架构

```
frontend/
  src/app/              应用壳、主题、viewport
  src/components/
    auth/LoginDialog        访问令牌登录
    chatInput/*             输入框 + 附件 + 语音 + 思考/搜索开关
    files/*                 附件卡片与预览
    knowledge/KnowledgePage  知识库独立页面、文档/分段管理
    markdown/*              Markdown / 代码 / KaTeX / Mermaid
    messages/*              消息列表、分支切换、朗读、重新生成
    search/*                引用角标、悬浮来源卡片、搜索面板
    session/*               会话视图、欢迎页、移动端顶栏
    settings/SettingsDialog 主题、语言、音色、位置、数据管理、服务状态
    sider/*                 会话列表侧栏 + 知识库/设置入口
    base/*                  按钮、弹窗、Toast 等基础组件
  src/services/
    api/client.ts           相对路径请求、X-API-Key、SSE → chat-demo 事件
    api/documents.ts        知识库接口
    api/sse.ts              SSE 解析
    attachments.ts          附件队列（当前本地登记，不上传远端）
    auth.ts                 启动鉴权、登录状态
    chat/store.ts           会话、流式、分支与草稿状态（保留原逻辑）
    chat/db.ts              后端会话读写 + 本地附件原件
    chat/reply.ts           流式事件 → 消息块
    speech/readAloud.ts     浏览器 SpeechSynthesis 朗读
    settings.ts             localStorage 设置
```

构建工具保留源项目的 rspack + pnpm（Node 22），API 地址改为相对路径：

- 开发：`pnpm dev` 启动 8090，rspack dev server 把 `/api`、`/actuator` 代理到 `localhost:8080`。
- 生产：`pnpm build` 输出 `dist/`，由 Dockerfile 复制进 Spring Boot `static/`。

## 数据映射

| 后端 | 前端 |
|------|------|
| `GET /api/rag/sessions` | `SessionSummary[]`（id/title/updatedAt） |
| `GET /api/rag/sessions/{id}/messages` | `Session.messages`，assistant 的 `content` 映射为单个文本块 |
| `POST /api/rag/stream` `search:true` | 强制走知识检索，先下发文档命中 |
| `POST /api/rag/stream` `search` | 翻译为 `server_tool_use` + `web_search_tool_result`，渲染搜索行与来源面板 |
| `POST /api/rag/stream` `thinking` | 翻译为 thinking 内容块（`thinking_delta`） |
| `POST /api/rag/stream` `token` | 翻译为 `content_block_delta`，追加到 assistant 文本块 |
| `POST /api/rag/stream` `done` | citations 转为 `citations_delta`，随后补 `message_delta`（标题）与 `message_stop` |
| `POST /api/rag/stream` `error` | assistant 消息进入 error 状态并展示原因 |
| `PUT /api/rag/sessions/{id}` | 重命名（新增后端接口） |
| `DELETE /api/rag/sessions/{id}` | 删除会话 |
| `GET /api/documents/{docId}/preview` | 来源卡片 / 引用点击后的内联预览（PDF、文本） |
| `GET/POST/DELETE /api/documents...` | 知识库独立页面 |
| `GET /api/auth/status` | 启动时判断是否需要登录 |
| `POST /api/auth/login` | 校验并保存访问令牌 |

新会话由前端生成随机 ID，随第一条消息发给后端；后端按会话 ID 落库。标题取第一条提问
（后端 `updateSessionOnMessage` 保留已有标题），前端通过 `PUT /api/rag/sessions/{id}`
同步侧边栏中的标题；会话列表由后端返回，并补充 `createdAt` 供侧边栏按日期分组。

引用：后端返回 `{index, source, sourceUrl, chunkContent}`。`sourceUrl` 指向
`/knowledge/{docId}/chunks`，前端改写为文档下载地址；渲染前把正文中的 `[n]` 替换为
`[citation:n]` 角标，悬停显示来源卡片，点击打开原文档。同一文档的多个分段按 URL
去重为一张来源卡片，引用自带 `markerIndex`，保证角标编号与去重后的卡片一致。

智能搜索：`POST /api/rag/stream` 增加 `search` 字段；为 true 时后端跳过意图分流，
直接执行知识检索，并在生成回答前下发：

```
event: search
data: {"query":"...","results":[{"docId":"...","chunkId":"...","name":"总目录.md",
      "sourceUrl":"/knowledge/{docId}/chunks","chunkText":"...","score":0.97,
      "uploadTime":"2026-05-24 07:19:13"}]}
```

前端把命中转换为 `server_tool_use(kind=search)` 与 `web_search_tool_result`，
复用 chat-demo 的「已检索 N 个文档」行、缩略图与右侧来源卡片面板。文档名、上传时间
由后端通过 SQLite `documents` 表补齐，前端无需额外请求。

## 鉴权

- 访问令牌沿用 chat-demo 的设置项，保存在 `localStorage`（`chat-demo:api-key`），
  所有请求带 `X-API-Key`；设置弹窗中的「访问令牌」字段可随时修改。
- 启动时调用 `/api/auth/status`：`authEnabled=false` 时直接进入；否则无有效令牌则弹出登录框。
- 任意请求返回 401 时清空状态并弹出登录框。
- 开发 profile 默认关闭鉴权，因此本地通常不出现登录框。

## 测试与验证

已完成的验证：

- `pnpm type`、`pnpm lint`、`pnpm build` 全部通过。
- `mvn test`（排除需要外部服务的集成测试）68 个测试全部通过。
- 启动 Milvus + 后端（dev）+ rspack dev server，浏览器实测（恢复后的原界面）：
  - 欢迎页显示全部入口：深度思考、智能搜索、语音输入、上传文件、发送；
  - 开启深度思考后，Qwen3 的 `reasoning_content` 以「已思考（用时 N 秒）」
    折叠区流式展示，随后输出正文；未开启时直接输出正文；
  - 开启智能搜索后，回答上方出现「已检索 N 个文档」，点击后右侧面板列出
    文档卡片（知识库 / 上传日期 / 文件名 / 分段摘要），点击卡片在新标签内联
    预览原文档（PDF 用浏览器阅读器，文本按纯文本），不再强制下载；
  - Qwen 省略 Markdown 空格时（如 `###结论`、`1.内容`、`-内容`），前端统一补齐，
    标题与列表仍按标准 Markdown 渲染；
  - 新对话发送问题，SSE 逐字输出，正文内 `[n]` 渲染为可悬停的引用角标，
    来源卡片链接指向 `/api/documents/{docId}/download`；
  - 刷新后会话列表保留，重新打开历史会话能恢复正文与引用；
  - 知识库为独立主页面（不是弹窗），文档列表为一级视图，每行提供「管理分段」按钮；
    点击后进入独立的双栏分段管理器：左侧是可搜索的紧凑分段列表，右侧显示选中
    分段全文、字数与编辑/删除操作，添加分段也在右侧编辑；面包屑
    「知识库 / 文档名」返回文档列表，不再占用聊天返回按钮；
    移动端通过顶部菜单打开侧边栏切换会话，分段管理器自动改为上下布局；
  - 设置新增「服务状态」分组：应用、Milvus、SiliconFlow、SQLite、磁盘空间
    五项实时状态，支持刷新并显示最后检查时间；
  - 设置弹窗保留通用设置（主题、语言、朗读音色、位置）与数据管理
    （访问令牌、历史导入/导出、删除全部）；历史导出可正常下载 ZIP；
  - 朗读按钮使用浏览器 SpeechSynthesis，可播放/停止；
  - 移动端抽屉、浅色/深色主题、中英文切换；
  - 开启 `security.api-key.enabled=true` 后出现登录框，输入 `data/auth-token.txt` 中的令牌后会话列表自动加载。
- 将 `frontend/dist` 放入 Spring Boot `static/` 后，`/`、JS/CSS、favicon 均返回 200，
  8080 与 8090 展示同一套恢复后的界面。
- 修复 Java 17 在 Windows 下默认 GBK 导致 Milvus BM25 拒绝中文查询的问题：
  `spring-boot:run`、surefire 与 Docker 运行时均显式设置 `-Dfile.encoding=UTF-8`。

截图见 `docs/screenshots/`（welcome、chat、thinking、smart-search、knowledge、
knowledge-chunks、settings、settings-data、status）。
