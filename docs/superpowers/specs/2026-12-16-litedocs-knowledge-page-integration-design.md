# LiteDocs 风格知识库页面整合设计

日期：2026-12-16
状态：待实施

## 背景

当前知识库页面是「文档列表 → 分段管理器」两级视图，仅支持扁平文档列表和纯文本/PDF 简单预览。
`E:\Workspace\litedocs-demo`（轻文档 LiteDocs）是一个语雀风格的文档浏览 demo：左侧一级文件夹
目录树 + 右侧 `@file-viewer/*` 多格式查看器（Word / PDF / 表格 / PPT / 文本 / 图片），
目录树存 localStorage，文件上传为内存 mock。

本设计将 LiteDocs 的界面与查看器整合进本项目，作为新的知识库页面，并把其数据层接到
Spring Boot 后端。第一阶段先打通基础功能，后续再扩展。

## 目标

- 知识库页面替换为 LiteDocs 风格：左侧目录树侧栏（文件夹 + 文档）+ 右侧文件查看区。
- 前端在现有 React SPA 内用 React 组件重写（rspack 构建，沿用现有主题、鉴权、i18n、Toast）。
- 后端新增一级文件夹、排序、重命名、移动/排序、复制、标题+正文搜索接口。
- 上传支持 LiteDocs 列出的全部格式；解析失败或解析不出文本不阻塞上传，原文件照常保存和预览。
- 保留原有文档上传、下载、预览、删除能力与 chunk 相关后端接口（界面入口移除）。
- 所有新增文案接入现有 i18n（zh / en）；样式适配现有浅色/深色主题。

## 非目标（第一阶段不做）

- 移动端抽屉 / 侧栏收起悬浮胶囊等响应式适配（桌面端优先，保持基本可用）。
- 知识库页面的「分段管理」入口（后端 `/chunks` 接口保留不动）。
- 复制文档时重建向量索引（副本 `chunk_count=0`，不参与正文检索）。
- 文件夹嵌套（仅一级文件夹，文件夹内只放文档，沿用 LiteDocs 规则）。
- Markdown 在线编辑保存、历史导入导出、权限体系、大文件分片上传。
- 修改现有聊天 / 引用 / 会话功能。

## 架构

```
litedocs-demo（原生 TS + Vite）        wok-rag-agent（React + rspack + Spring Boot）
├─ main.ts 目录树/交互  ──移植──►  frontend/src/components/knowledge/*（React 组件）
├─ style.css 样式       ──移植──►  同目录 CSS Modules + 现有主题变量
├─ store.ts 树模型      ──替换──►  services/api/knowledge.ts（后端接口）
├─ fileService.ts mock  ──替换──►  后端 /api/documents/{id}/preview + FileStorageService
└─ @file-viewer/* 查看器 ──复用──►  mountViewer + 手动注册 6 组 renderer + public/vendor 资源
```

## 后端设计

### 数据模型（SQLite）

新增表：

```sql
CREATE TABLE IF NOT EXISTS knowledge_folders (
    folder_id   TEXT PRIMARY KEY,
    name        TEXT NOT NULL,
    sort_order  INTEGER NOT NULL DEFAULT 0,
    created_at  TEXT NOT NULL DEFAULT (datetime('now'))
);
```

`documents` 表新增两列（应用启动时检查 `PRAGMA table_info(documents)`，缺列则 `ALTER TABLE`）：

- `folder_id TEXT` — NULL 表示根目录；文件夹只有一级，不嵌套。
- `sort_order INTEGER NOT NULL DEFAULT 0` — 同级排序。

排序语义：根级「文件夹在前、文档在后」两段各自按 `sort_order` 升序；文件夹内文档按
`sort_order` 升序。同级查询以 `sort_order ASC, upload_time DESC` 为次序，使迁移后的已有文档
（`sort_order=0`）保持按上传时间倒序。写入排序由后端统一重编号（步长 1000），前端只传目标
位置（0 起始索引）。

新增 `FolderRepository`；扩展 `DocumentRepository`：保存/查询带出 `folder_id` 与 `sort_order`，
新增 `rename`、`updateLocation`、`updateSortOrder`、按 `folder_id` 查询等方法。

### 接口

**扩展 `DocumentController`（`/api/documents`）**

| 方法 | 路径 | 说明 |
|------|------|------|
| GET | `/api/knowledge/tree` | 聚合目录树：`{ folders: [{ id, name, sortOrder, documents: [DocInfo] }], rootDocuments: [DocInfo] }`，前后端排序一致 |
| POST | `/api/documents/upload` | 新增可选表单参数 `folderId`（空 / 缺省为根目录，非空时校验存在）；其余流程见「上传流程」 |
| PATCH | `/api/documents/{docId}` | 请求体 `{ "name": "..." }` 重命名；名称去空白后非空、<=255 字符；磁盘文件不改名 |
| PUT | `/api/documents/{docId}/location` | 请求体 `{ "folderId": string \| null, "position": number }` 移动 / 排序到目标作用域文档列表的第 `position` 位 |
| POST | `/api/documents/{docId}/copy` | 请求体 `{ "folderId": string \| null, "position": number }` 复制文档到目标位置，见「复制语义」 |
| GET | `/api/documents/search?q=...&limit=20` | 标题 + 正文搜索，见「搜索」 |

`DocInfo` 字段：`id`、`name`、`source`、`uploadTime`、`chunkCount`、`folderId`、`sortOrder`。
现有 `GET /api/documents` 返回增加 `folderId`、`sortOrder`，其余不变。

`GET /{docId}/download` 与 `GET /{docId}/preview` 的 `Content-Disposition` 文件名改为读取
`documents.name`（原先取磁盘路径末尾，改名后不一致）；`preview` 的 Content-Type 规则不变。
chunk 相关接口 `/chunks`、`POST /{docId}/chunks`、`PUT/DELETE /chunks/{milvusId}` 保持不变。

**新增 `FolderController`（`/api/folders`）**

| 方法 | 路径 | 说明 |
|------|------|------|
| GET | `/api/folders` | 文件夹列表，按 `sort_order` 升序 |
| POST | `/api/folders` | 请求体 `{ "name": "..." }`，新建文件夹并放到根级最前（position 0） |
| PATCH | `/api/folders/{folderId}` | 请求体 `{ "name"?: "...", "position"?: number }`，重命名和/或调整根级文件夹顺序 |
| DELETE | `/api/folders/{folderId}` | 删除文件夹及其中所有文档（Milvus chunks、磁盘文件、SQLite 记录逐条删除），返回 `{ status, deletedDocuments, failedDocuments }` |

错误约定沿用现有风格：400 参数非法，404 资源不存在，409 上传重复文件；错误体带 `error` 与 `message`。

### 上传流程（解析失败不阻塞）

1. 计算 SHA-256，重复检查保持现状（`findByHash` 命中返回 409）。
2. 保存原文件到 `FileStorageService`（先落盘，保证任何格式都可预览 / 下载）。
3. 校验 `folderId`（若提供）。
4. 尝试解析 + 切块 + 向量化入库：
   - 解析失败 / 解析内容为空 / 切块结果为空：不创建 Milvus 记录，保存文档记录
     `chunk_count=0`，返回 200 并在响应中带 `indexed: false` 与 `warning` 文案。
   - Embedding API 异常：按现有错误处理返回失败（同时清理已落盘文件与 SQLite 记录，避免半成品）。
5. 成功入库返回 `indexed: true`，其余字段同现有返回 + `folderId`、`sortOrder`（新文档放在目标
   作用域最前，position 0）。

### 复制语义

`POST /api/documents/{docId}/copy`：

- 复制磁盘原文件（新路径，使用新 `docId`），新建文档记录：`name` 为 `原名 (副本).ext`
  （无扩展名则只追加 ` (副本)`；重名时依次追加 ` (副本2)` 等），`chunk_count=0`，
  `file_hash=''`（不参与重复检查），`source` 沿用原值。
- **不解析、不切块、不向量化**，副本可预览 / 下载 / 改名 / 移动，不参与 RAG 检索与正文搜索。
- 原文档无 `file_path` 或磁盘文件不存在时返回 404。

### 搜索（标题 + 正文）

`GET /api/documents/search?q=&limit=`：

- 空白 `q` 返回 `{ results: [], total: 0 }`。
- 标题命中：SQLite `name LIKE '%q%'`（`LIKE` 大小写不敏感），摘要直接使用文件名。
- 正文命中：复用 `milvusService.bm25Search(q, 20)`，按 `doc_id` 聚合取最高分 chunk；摘要取命中
  chunk 中查询词首次出现位置附近约 80 字（找不到字面子串则取 chunk 开头 80 字）。
- 合并去重：标题命中在前，正文命中按得分降序；丢弃已删除 / 不存在的 docId；按 `limit` 截断。
- 返回：`{ results: [{ docId, name, folderId, snippet, matchedIn: "title" | "content", score }], total }`；
  `total` 为按 `limit` 截断前合并去重后的命中总数。
- 降级：Milvus 调用异常时记录 warn，仅返回标题命中结果，不返回 500。

## 前端设计

### 依赖与构建适配

新增依赖：`@file-viewer/core`、`@file-viewer/renderer-word`、`@file-viewer/renderer-pdf`、
`@file-viewer/renderer-spreadsheet`、`@file-viewer/renderer-pptx`、`@file-viewer/renderer-text`、
`@file-viewer/renderer-image`、`@file-viewer/capability-pdf-identity-repair`、
`@file-viewer/capability-pptx-charts`、`lucide-static`（图标直接使用 SVG 文件或接入现有 icons）。

不使用 `@file-viewer/vite-plugin`（仅支持 Vite），改为：

- `src/services/fileViewer/registry.ts`：静态导入各 renderer 导出的渲染器对象
  （`wordRenderer`、`pdfRenderer`、`spreadsheetRenderer`、`pptxRenderer`、`textRenderer`、
  `imageRenderer`），调用 `registerFileViewerAutoRendererPreset([...], { id: 'ragsprout' })` 注册；
  导入 capability 包注册可选能力；调用 `setDefaultFileViewerAssetBaseUrl('/vendor')`。
- 复制 `litedocs-demo/public/vendor/`（约 12MB，pdf worker/cmaps/字体、docx/xlsx/pptx worker 等
  303 个运行时文件）与 `public/flyfish-viewer-assets.json` 到 `frontend/public/`，由现有
  `CopyRspackPlugin` 复制到 `dist`。
- `rspack.config.ts` 增加 `resolve.alias`：`heic2any`、`prettier/*` 指向
  `src/stubs/` 里的占位模块（从 litedocs 的 `src/stubs` 移植），关闭未使用的重型依赖。
- 格式白名单与校验从 litedocs `formats.ts` 移植到 `components/knowledge/formats.ts`
  （6 组 renderer 实际支持的扩展名、100MB 上限）。

### 文件获取（兼容鉴权）

查看器需要原始文件内容。统一通过现有 `services/api/client.ts` 的 `request()`（带 `X-API-Key`）
请求 `GET /api/documents/{docId}/preview` 获取 Blob，构造 `new File([blob], doc.name)`
传给 `mountViewer` 的 `file` 选项；401/403 由 `request()` 触发现有登录框。不直接传 URL，
避免鉴权开启时 `<file-viewer>` 自身请求缺少请求头。

### 组件与模块

`frontend/src/components/knowledge/`：

- `KnowledgePage.tsx`（重写）：整页布局（左侧知识库侧栏 + 右侧查看区）；加载目录树；管理当前
  选中文档；组合侧栏、查看器、弹框、空态欢迎页。
- `formats.ts`：支持格式白名单、`ACCEPT_ATTR`、`validateUploadFile`。
- `tree.ts`：`KnowledgeDoc` / `KnowledgeFolder` / `KnowledgeTree` 类型与纯函数
  （查找文档、定位路径、收集文档 ID、文件夹内节点判断等）。
- `hooks/useKnowledgeTree.ts`：目录树加载 / 刷新 / 错误状态与所有写操作（新建文件夹、改名、
  移动、复制、上传、删除）的封装。
- `KnowledgeTreeSidebar.tsx` + `.module.css`：标题栏与「上传文档」大按钮、搜索入口、目录工具
  （全部折叠 / 全部展开、定位当前文档、新建文件夹）、树行（图标、标题、文件夹折叠箭头、省略号
  菜单按钮）、键盘导航（上下方向键 / Enter / Space / 左右折叠）、HTML5 拖拽（before / after /
  inside；文件夹仅能停留在根级，不能拖入文件夹）。
- 菜单操作：行内重命名（只编辑文件名主体、后缀固定）、移动到…、复制到…、删除（确认弹框）。
- `DocumentViewer.tsx` + `.module.css`：命令式封装 `mountViewer`（effect 内挂载、卸载 / 切换文档
  时 `destroy()` 清理、`run` 序号防异步竞态）；状态占位：加载中、加载失败（重试 + 下载）、
  暂不支持（扩展名不在白名单）、缺少原始文件；复制 litedocs 的 Shadow DOM 工具条样式覆写，
  主题跟随当前应用主题（浅 / 深）。
- `FolderPickerDialog.tsx`：单选文件夹弹框（根目录 + 各文件夹），三种模式：上传（默认不选
  根目录，可再次点击取消）、移动（当前位置禁用）、复制（默认选中当前所在文件夹）。
- `SearchDialog.tsx`：`Ctrl/Cmd + K` 或侧栏搜索图标打开；输入防抖 250ms 调用搜索接口；结果
  展示文档名（高亮命中）+ 摘要；点击或回车定位并打开文档（展开所在文件夹），Esc 关闭。
- 删除确认、行内重命名使用弹框 / 输入框，toast 复用现有 `showToast`。

### 状态与数据流

- **进入页面**：`GET /api/knowledge/tree` → 渲染树；自动打开上次打开的文档（localStorage 记
  docId，若已不存在则第一条文档）；无文档时显示欢迎页（上传按钮）。
- **选择文档**：客户端展开祖先文件夹 → 拉取文件 Blob → 挂载查看器；切换时先销毁旧查看器。
- **上传**：点击「上传文档」→ `FolderPickerDialog` 选目标位置 → 多选文件选择器（按白名单过滤，
  不支持 / 超限跳过并提示）→ 逐个 `POST /api/documents/upload`（带 `folderId`）→ 成功后刷新树、
  展开并打开第一个上传文件；`indexed: false` 时 toast 提示「已保存，未能解析文本，不参与检索」。
- **拖拽 / 移动 / 复制 / 重命名 / 新建文件夹 / 删除**：调用对应接口成功后刷新目录树；当前打开
  的文档不受影响（被删除时回退到树中第一条文档或空态）。
- **删除文件夹**：确认文案带「及其中的所有内容」→ `DELETE /api/folders/{id}` → 刷新树并按需
  切换当前文档。
- **搜索**：输入 → `GET /api/documents/search` → 结果列表；选择结果定位文档。

### i18n 与样式

- 新增文案在 `frontend/src/i18n/zh.ts` 与 `en.ts` 中同步添加（知识库标题、上传文档、搜索占位、
  新建文件夹、空文件夹、移动 / 复制 / 重命名 / 删除、确认文案、查看器状态等）。
- 样式迁为 CSS Modules，颜色 / 边框 / 圆角 / 字体对齐现有 `app/theme.css` 变量；布局沿用
  LiteDocs 的侧栏宽度、树行样式、查看器区域、空态欢迎页。

## 错误处理

- 目录树加载失败：占位提示 + 重试按钮；写操作失败：toast 显示后端 `message`，本地状态不变。
- 上传：不支持格式 / 超过 100MB 前端跳过并提示；后端 409 重复、解析失败不阻塞、Embedding 失败
  正常报错；多文件上传逐个处理，最终汇总失败项。
- 查看器：请求失败或 `onStateChange` 报错 → 错误占位（重试 + 下载）；不支持的扩展名 → 暂不支持
  占位（提供下载）；无原文件 → 缺少原始文件占位。
- 搜索：请求竞态用序号 / AbortController 丢弃过期响应；Milvus 异常后端降级为标题搜索。
- 401 / 403 由现有 `request()` 统一唤起登录框。
- 删除文件夹时单个文档删除失败记录日志并继续，接口返回 `deletedDocuments` / `failedDocuments`，
  前端提示部分失败。

## 测试与验证

- 后端单测：新增 `KnowledgeTreeService`（排序重编号、移动 / 复制位置计算）与
  `KnowledgeSearchService`（标题优先合并、摘要截取、降级）纯逻辑单测，mock repository / Milvus；
  `mvn test` 全量通过。
- 接口验证：dev profile 启动后端，用 curl / Postman CLI 依次验证 folders CRUD、tree、upload
  （md / pdf / 图片 / 解析失败格式）、rename、location、copy、search、delete；再用 prod profile
  验证 `X-API-Key` 鉴权下接口正常。
- 前端：`pnpm type`、`pnpm lint`、`pnpm build` 通过；手动走查上传各格式、各查看器状态、拖拽三种
  落点（含文件夹限制）、搜索定位、深色主题、鉴权开启时预览、空目录欢迎页。
- 前置验证（实现第一步）：最小 rspack 构建验证 `@file-viewer` 6 组 renderer 可打包并挂载预览；
  若个别 renderer 不兼容，回退方案是仅对该 renderer 改用 litedocs 预构建产物加载，并在实现中
  记录差异。

## 风险

- rspack 与 `@file-viewer` 渲染器包的兼容性未知（Vite 插件负责的 chunk 规划与资源路径在
  rspack 下需手动等价配置）；通过实现第一步的最小构建验证尽早暴露。
- 12MB 的 `public/vendor` 运行时资源进入仓库会增大仓库体积；作为可复现的生成产物一次性提交。
- 单文件预览走 Blob 加载，100MB 大文件占用内存较高；第一阶段沿用 100MB 上限。

## 后续扩展

分段管理入口回归、移动端抽屉与侧栏收起胶囊、复制时重建索引、上传时新建文件夹、Markdown 编辑
保存、文件夹嵌套、批量操作、正文搜索从 BM25 升级为分词子串匹配等。
