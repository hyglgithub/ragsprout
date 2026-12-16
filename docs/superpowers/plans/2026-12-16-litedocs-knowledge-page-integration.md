# LiteDocs 风格知识库页面整合 Implementation Plan

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:executing-plans to implement this plan task-by-task. Steps use checkbox (`- [ ]`) syntax for tracking.

**Goal:** 将 LiteDocs 的目录树 + 多格式文件查看器整合为新的知识库页面，并对接新增的后端文件夹/排序/重命名/复制/搜索接口。

**Architecture:** 后端在 SQLite 增加 `knowledge_folders` 表与 `documents.folder_id/sort_order` 列，新增 `KnowledgeService` / `KnowledgeSearchService` 与 `/api/folders`、`/api/knowledge/tree` 等接口；前端将 litedocs 的 vanilla TS 界面重写为 `frontend/src/components/knowledge/` 下的 React 组件，复用 `@file-viewer/core` 的 `mountViewer` 与 6 组 renderer，静态运行时资源从 litedocs-demo 的 `public/vendor` 复制。

**Tech Stack:** Spring Boot 3.2.5 + JdbcTemplate/SQLite + Milvus；React 18 + rspack + CSS Modules + Zustand + `@file-viewer/core@3.4.0`。

设计依据：`docs/superpowers/specs/2026-12-16-litedocs-knowledge-page-integration-design.md`。

---

## Task 1: 后端数据模型与迁移

**Files:**
- Modify: `src/main/resources/schema.sql`
- Modify: `src/main/java/com/ragsprout/agent/config/SQLiteConfig.java`
- Create: `src/main/java/com/ragsprout/agent/repository/FolderRepository.java`
- Modify: `src/main/java/com/ragsprout/agent/repository/DocumentRepository.java`
- Modify: `src/main/java/com/ragsprout/agent/service/document/FileStorageService.java`（按 docId 前缀避免同名覆盖）
- Modify: `src/main/resources/application.yml`（multipart 上限 100MB）

**Steps:**
- [ ] `schema.sql` 增加 `knowledge_folders` 表与 `documents.folder_id`、`documents.sort_order` 列
- [ ] `SQLiteConfig` 启动时用 `PRAGMA table_info(documents)` 检查并 `ALTER TABLE` 补列
- [ ] `FolderRepository`：insert / findAll / findById / exists / updateName / updateSortOrder / delete / minSortOrder
- [ ] `DocumentRepository`：`save` 增加 folderId、sortOrder；新增 `listByFolderOrdered`、`minSortOrder`、`updateName`、`updateFolderAndSortOrder`、`searchByName`、`findNameByDocId` 安全读取
- [ ] `FileStorageService.store` 存储文件名改为 `{docId}-{sanitized name}`，防止同名覆盖；新增 `readBytes(filePath)`
- [ ] `mvn -q -DskipTests compile` 通过

## Task 2: 后端 KnowledgeService 与接口

**Files:**
- Create: `src/main/java/com/ragsprout/agent/service/knowledge/KnowledgeService.java`
- Create: `src/main/java/com/ragsprout/agent/service/knowledge/KnowledgeSearchService.java`
- Create: `src/main/java/com/ragsprout/agent/controller/FolderController.java`
- Modify: `src/main/java/com/ragsprout/agent/controller/DocumentController.java`

**Steps:**
- [ ] `KnowledgeService`：`tree()`、`createFolder`、`updateFolder`（改名/position 重排，步长 1000）、`deleteFolder`（级联删除文档）、`renameDocument`、`moveDocument`、`copyDocument`（复制文件、`chunk_count=0`、`file_hash=''`、命名 ` (副本)`）
- [ ] `KnowledgeSearchService.search(q, limit)`：标题 SQL LIKE 命中在前 + Milvus `bm25Search(q, 20)` 按 doc_id 聚合正文命中，摘要截取约 80 字，Milvus 异常降级，`total` 为截断前总数
- [ ] `FolderController`：`/api/folders` GET/POST/PATCH/DELETE
- [ ] `DocumentController`：`GET /api/knowledge/tree`、`GET /api/documents/search`、`PATCH /api/documents/{docId}`、`PUT /api/documents/{docId}/location`、`POST /api/documents/{docId}/copy`；上传支持 `folderId` 且解析失败/空内容不阻塞（`indexed=false`，仍落盘并写记录）；下载/预览文件名取 `documents.name`
- [ ] 新增单测：`KnowledgeServiceTest`（排序重编号、复制命名、树组装）与 `KnowledgeSearchServiceTest`（标题优先合并、摘要、降级）
- [ ] `mvn test` 通过（集成测试需环境变量，跳过方式与现有用例一致）

## Task 3: 前端依赖与查看器构建适配

**Files:**
- Modify: `frontend/package.json`（`@file-viewer/core`、6 个 renderer、2 个 capability）
- Create: `frontend/src/stubs/heic2any.ts`、`frontend/src/stubs/prettier.ts`
- Modify: `frontend/rspack.config.ts`（resolve.alias 指向 stubs）
- Create: `frontend/src/services/fileViewer/registry.ts`
- Copy: `E:/Workspace/litedocs-demo/public/vendor` → `frontend/public/vendor`、`flyfish-viewer-assets.json` → `frontend/public/`

**Steps:**
- [ ] `pnpm install`（新增依赖）
- [ ] 复制 vendor 资源与 stubs，配置 rspack alias
- [ ] `registry.ts` 导入 6 个 renderer（`wordRenderer` / `pdfRenderer` / `spreadsheetRenderer` / `pptxRenderer` / `textRenderer` / `imageRenderer`）与 2 个 capability，调用 `registerFileViewerAutoRendererPreset([...], { id: 'ragsprout' })` 与 `setDefaultFileViewerAssetBaseUrl('/vendor')`
- [ ] `pnpm build` 验证 `@file-viewer` 可被 rspack 打包

## Task 4: 前端知识库数据层与工具

**Files:**
- Modify: `frontend/src/services/api/knowledge.ts`（新）
- Create: `frontend/src/components/knowledge/formats.ts`（移植 litedocs）
- Create: `frontend/src/components/knowledge/tree.ts`
- Create: `frontend/src/components/knowledge/hooks/useKnowledgeTree.ts`
- Modify: `frontend/src/i18n/zh.ts`、`frontend/src/i18n/en.ts`

**Steps:**
- [ ] `knowledge.ts`：tree、folders CRUD、upload(folderId)、rename、move、copy、search、fetchFileBlob（用 `request()` 带鉴权头）
- [ ] `formats.ts` / `tree.ts` 移植与纯函数
- [ ] `useKnowledgeTree`：加载、错误、刷新与写操作封装
- [ ] i18n 新增知识库页面文案（zh/en 同步）

## Task 5: 前端知识库页面组件

**Files:**
- Rewrite: `frontend/src/components/knowledge/KnowledgePage.tsx`
- Rewrite: `frontend/src/components/knowledge/KnowledgePage.module.css`
- Create: `frontend/src/components/knowledge/KnowledgeSidebar.tsx` + `.module.css`
- Create: `frontend/src/components/knowledge/DocumentViewer.tsx` + `.module.css`
- Create: `frontend/src/components/knowledge/FolderPickerDialog.tsx`
- Create: `frontend/src/components/knowledge/SearchDialog.tsx` + `.module.css`
- Modify: `frontend/src/components/base/icons.tsx`（补充所需图标）

**Steps:**
- [ ] 侧栏：标题、搜索按钮、上传大按钮、新建文件夹、全部折叠/展开、定位当前、树行（折叠、省略号菜单、行内重命名、右键菜单）、键盘导航、HTML5 拖拽（before/after/inside，文件夹仅根级）
- [ ] `DocumentViewer`：拉取 Blob→File，`mountViewer` 生命周期/竞态、状态占位（loading/error 重试+下载/unsupported/missing）、Shadow DOM 工具条样式覆写、主题跟随
- [ ] 弹框：上传选文件夹（默认根、可取消）、移动（当前位置禁用）、复制（默认当前文件夹）、删除确认、搜索（Ctrl/Cmd+K，防抖，点击定位）
- [ ] 删除旧 `KnowledgePage` 的分段管理逻辑（保留 `knowledgeViewState.ts`）

## Task 6: 验证

- [ ] `mvn test`（至少编译 + 单测通过）
- [ ] `pnpm type`、`pnpm lint`、`pnpm build` 通过
- [ ] dev profile 启动后端，用 curl 冒烟：folders CRUD / tree / upload(含解析失败格式) / rename / location / copy / search / delete folder
