# CLAUDE.md

This file provides guidance to Claude Code (claude.ai/code) when working with code in this repository.

## Build & Test Commands

```bash
# Build (skip tests)
mvn clean package -DskipTests

# Run all tests
mvn test

# Run a single test class
mvn test -Dtest=RagPipelineTest

# Run a single test method
mvn test -Dtest=RagPipelineTest#testExecute

# Run the application
mvn spring-boot:run

# Run with dev profile (DEBUG logging)
mvn spring-boot:run -Dspring-boot.run.profiles=dev
```

Integration tests (`RagIntegrationTest`, `EndToEndTest`, `TestDataInitializer`, `ProductionFeaturesTest`, `RagSproutApplicationTests`) run under the `test` profile (`src/test/resources/application-test.yml`): isolated SQLite file `target/ragsprout-test.db`, storage under `target/test-data/`, Milvus collection `customer_service_chunks_test` and a test auth token path — they never touch the live database/collection. Live LLM tests need `SILICONFLOW_API_KEY` (RagIntegrationTest skips via `assumeTrue` when unset); `TestDataInitializer` deletes its own `faq-001` rows.

## Required Environment

- **Java 17**
- **Maven** (wrapper not included, use system `mvn`)
- **SILICONFLOW_API_KEY** — required for all LLM/embedding/rerank API calls
- **Docker** — for Milvus infrastructure (`docker-compose.yml` starts Milvus + etcd + RustFS + Attu)

## Architecture

Agentic RAG platform built on Spring Boot 3.2.5. Answers questions by retrieving relevant document chunks from Milvus and generating answers via SiliconFlow-hosted Qwen models.

Base package: `com.ragsprout.agent`. Runs on port 8080. Uses Lombok (`@Data`, `@RequiredArgsConstructor`, `@Slf4j`) throughout — no manual getters/setters/constructors. JSON serialization via Gson (not Jackson).

### Core Pipeline (`RagPipeline.execute()`)

1. **Session memory** — load conversation history (sliding window)
2. **Intent classification** — `IntentClassifier` routes to one of four paths (see below)
3. **Knowledge path**: Query rewrite → Embed → Hybrid search (dense + BM25 sparse, RRF fusion) → Rerank → Generate with function calling → Save to memory
4. **Tool path**: Skip RAG, call `functionCallService.chatWithTools()` directly
5. **Chitchat path**: Use LLM reply from classification call (no second LLM call); rule-based fast-path for short greetings
6. **Clarification path**: Use LLM reply from classification call; saved to session memory and SQLite like other turns

Intent classification uses a hybrid approach: rule-based chitchat keywords (short queries <=6 chars) + LLM fallback via `SiliconFlowClient`. The classifier prompt also generates reply content for chitchat/clarification intents in the same API call. History injected into prompts is bounded by `TextUtil.formatHistory()` (message truncation + oldest-first dropping).

Streaming requests with `docIds` (chat attachments) skip intent routing and run the knowledge path with hybrid search filtered to `doc_id in [...]`; if the attached documents yield no hits the pipeline falls back to global hybrid search.

### Key Service Boundaries

- **`SiliconFlowClient`** — sole gateway to all SiliconFlow APIs (embed, chat, stream, rerank, tool calling, audio transcription, image vision). All external HTTP calls go through here via OkHttp. All non-stream calls go through `executeWithRetry()`: 408/429/5xx and network errors are retried 3 times with configurable backoff; other 4xx fail fast (`RagException.retryable`). Streaming calls retry transient failures only while no token/thinking has been emitted. Stream requests use `stream_options.include_usage` so the final chunk reports prompt/completion tokens. `vision()` posts OpenAI-compatible multimodal `content` (`image_url` data URL + text prompt) to `/chat/completions`.
- **`MilvusClientWrapper`** — sole gateway to Milvus. Auto-creates collection with HNSW (dense) + SPARSE_INVERTED_INDEX (BM25) indexes on startup. Provides both `search()` (dense vector) and `bm25Search()` (sparse BM25 via Milvus built-in function), each with an optional filter expression. All reads use `ConsistencyLevel.STRONG`; writes do not call `flush()` (manual flush triggered Milvus's flush rate limiter and slowed uploads/deletes). `deleteByDocId`/`queryByDocId` validate doc ids against `[A-Za-z0-9_-]{1,64}` before building `doc_id == "..."` filters (rejects other ids with `INVALID_DOC_ID`); `queryByPrimaryKey` throws `CHUNK_NOT_FOUND` (404) for missing chunks.
- **`SessionMemoryService`** — sessions and messages persisted in SQLite (`data/ragsprout.db`, tables: `sessions`, `messages`, `documents`). `SummaryMemoryService` hydrates recent messages + the persisted summary from SQLite on cache miss, compresses older messages asynchronously (single daemon thread, per-session guard) when estimated tokens exceed `memory.tokenThreshold`, and persists the summary to `sessions.summary`. Deleting a session clears both SQLite rows (messages explicitly deleted) and the in-memory cache.
- **`FunctionCallService`** — 2-round tool calling: send tool definitions → execute returned calls → send results back to LLM.

### Tool Calling Pattern

Tools implement `ToolHandler` interface (`getDefinition()` + `execute()`), registered via `ToolRegistry` via `@PostConstruct`. Three tools registered: `SearchKnowledgeBaseTool` (calls `RagPipeline.executeWithoutTools()` to avoid recursion), `GetUserAnnualLeaveTool` (mock HR data), `GetOrderStatusTool` (mock logistics data).

`FunctionCallService.chatWithTools()` checks `!config.isEnabled()` — when `enabled` is `false`, tool calling is skipped (falls back to plain chat). With the default `tool.enabled: true`, tool calling is active.

### Document Parsing & Chunking

`DocumentServiceImpl.parseDocument()` dispatches before Tika: `StructuredDocumentParser` (by extension) → image recognition → Tika `AutoDetectParser` (10MB handler).

- **Spreadsheets** (`xlsx`, `xlsm`, `xltx`, `xltm`, `xls`) — POI `WorkbookFactory` with `DataFormatter` + `FormulaEvaluator`; every non-empty sheet becomes a `## <sheet>` Markdown pipe table. The first row is detected as header heuristically, otherwise columns are named `列N` and the first row stays as data; duplicate/blank headers get cleaned. Caps: 2000 non-empty rows per sheet, 100 columns, ~600k chars total, with a truncation note. First non-default sheet name is stored as `suggestedTitle`.
- **CSV/TSV** — RFC 4180-style parser (quoted cells, escaped quotes, embedded newlines), delimiter sniffing (`,`, `\t`, `;`), UTF-8/UTF-16 BOM + strict UTF-8 → GB18030 fallback; output is a `# <fileName>` + Markdown table. Single-column files fall back to plain text.
- **DOCX** (`docx`, `docm`, `dotx`) — POI XWPF: heading styles/outline levels become Markdown `#`–`####`, list paragraphs (direct numbering or list styles such as `List Bullet` / `List Number` / Chinese list styles) `- `, tables Markdown tables; `suggestedTitle` from core title (up to 200 chars, truncated downstream) or first heading; parse failures fall back to Tika.
- **Legacy text** (`txt`, `md`, `markdown`, `log`) — non-UTF-8 bytes are decoded strictly as GB18030 instead of producing mojibake.
- **Images** (`png`, `jpg`, `jpeg`, `webp`, `gif`, `bmp`, `tif`, `tiff`, by extension or magic bytes) — `ImageRecognitionService` calls `SiliconFlowClient.vision()` with multimodal model `siliconflow.vision-model` (default `Qwen/Qwen3-VL-8B-Instruct`); images larger than 1600px or 4MB are downscaled/JPEG-encoded first. The prompt returns `标题 / 描述 / 文字`; description + OCR text becomes `text/plain` chunks prefixed `图片文件：<name>`, and `标题` becomes `suggestedTitle`. Disabled/failed recognition returns a failure with a sanitized reason (never leaks upstream response body).
- **Others** — Tika.

`ChunkService` chooses chunking by MIME type:
- **Markdown** (`text/markdown`, `text/x-markdown`, `text/x-web-markdown`, plus all structured parser outputs): `TextUtil.markdownChunk()` — section tree by heading level (h1→h4). Each heading's own body is emitted as its own chunk with ancestor heading prefixes; child sections recurse separately (no subtree merging, which previously duplicated parent headings and dropped newlines). Markdown tables inside long bodies split in row batches repeating parent headings, table header and separator row, keeping rows intact (an oversized single row splits into header-prefixed pieces). Tables whose header itself exceeds the budget (wide tables), or whose wide header leaves no room for full rows, are split into column groups, each with a valid subset header/separator and projected row cells; header-only tables still emit their header/separator chunk. Fenced code blocks (``` / ~~~) are not parsed as headings. Non-table text keeps sentence/paragraph boundaries.
- **All other types**: `TextUtil.recursiveChunk()` — recursive character splitting with separators (`\n\n`, `\n`, `。`, `.`, `!`, `?`).

**Auto-title** — `DocumentTitleService.resolveName()` renames the document display name (SQLite `name`, Milvus `source`, structured top heading or `图片文件：` prefix in chunk content) when the uploaded filename base is a generic default (`IMG_*`, `微信图片_*`, `Screenshot ...`, `新建 Microsoft Word 文档`, `未命名`, `Sheet1`, timestamp/hash names, etc.) and there is a valid title: `suggestedTitle` from parser/image recognition, or the first Markdown heading. This applies on upload and on reindex (failure-recovery path: previously unindexed generic-name docs are renamed once parsing succeeds). Upload/reindex responses then include `originalName` and `autoRenamed: true`; sanitization strips filesystem-invalid characters and bounds the name to 60 chars / 250 UTF-8 bytes. Stored file names stay `docId + ext`.

### Exception Model

`RagException` is the root with typed subtypes: `DocumentParseException`, `EmbeddingException`, `RetrievalException`, `GenerationException` (each carries a `retryable` flag). `GlobalExceptionHandler` maps `*_NOT_FOUND` codes to 404, `EMBEDDING_ERROR`/`RETRIEVAL_ERROR`/`GENERATION_ERROR` to 502, other `RagException` codes to 400, malformed JSON / missing or mistyped params to 400, oversized uploads to 413, unknown static resources to 404, and unexpected exceptions to 500.

## API Endpoints

### Auth (`AuthController`)

| Method | Path | Description |
|--------|------|-------------|
| POST | `/api/auth/login` | Validate token, returns 200 or 401 |
| GET | `/api/auth/status` | Check if `X-API-Key` header is valid |

### RAG (`RagController`, `StreamController`)

| Method | Path | Description |
|--------|------|-------------|
| POST | `/api/rag/query` | Synchronous RAG query (accepts `sessionId`) |
| POST | `/api/rag/stream` | SSE streaming RAG query; body `{question, sessionId, thinking, search, docIds, replaceLastTurn, attachments}`; blank question returns 400 `INVALID_QUESTION` |
| GET | `/api/rag/health` | Health check |

### Documents (`DocumentController`)

| Method | Path | Description |
|--------|------|-------------|
| GET | `/api/documents` | List all documents |
| POST | `/api/documents/upload` | Upload document (multipart; structured parsing / image OCR, chunking + embedding); duplicate content returns 200 with the existing document (`duplicate: true`); generic filenames auto-rename and return `autoRenamed: true` + `originalName` |
| POST | `/api/documents/{docId}/reindex` | Re-parse stored file, re-chunk, re-embed and replace Milvus chunks (restores old chunks if insert fails) |
| GET | `/api/documents/{docId}/download` | Download original file |
| GET | `/api/documents/{docId}/preview` | Inline preview (PDF) |
| GET | `/api/documents/{docId}/chunks` | List chunks for a document |
| POST | `/api/documents/{docId}/chunks` | Add a new chunk (text + auto-embed); text over 8000 UTF-8 bytes returns 400 `CHUNK_TOO_LONG` |
| PUT | `/api/documents/chunks/{milvusId}` | Update chunk text (re-embeds); validates id (`INVALID_CHUNK_ID` 400), text size and missing chunks (404); keeps the chunk's position in `chunk_order` |
| DELETE | `/api/documents/chunks/{milvusId}` | Delete single chunk (requires `docId` query param); decrements the chunk's real `doc_id` from Milvus and removes it from `chunk_order` |
| DELETE | `/api/documents/{docId}` | Delete document + all its chunks |

Upload persists in order file → Milvus → SQLite and rolls back earlier writes if a later step fails. Embedding batches requests (`siliconflow.embedding-batch-size`, default 32). Unparseable uploads are still stored with `indexed: false` and can be recovered via reindex.

### Sessions (`SessionController`)

| Method | Path | Description |
|--------|------|-------------|
| GET | `/api/rag/sessions` | List all sessions |
| GET | `/api/rag/sessions/{sessionId}/messages` | Get messages for a session |
| GET | `/api/rag/sessions/search?q=...` | Search chat history (wildcards escaped, one hit per session) |
| PUT | `/api/rag/sessions/{sessionId}` | Rename a session |
| DELETE | `/api/rag/sessions/{sessionId}` | Delete a session (messages + in-memory memory) |

### Speech (`SpeechController`)

| Method | Path | Description |
|--------|------|-------------|
| POST | `/api/speech/transcribe` | Transcribe an uploaded WAV/Ogg recording (max 8MB) via SiliconFlow `/audio/transcriptions`, returns `{text}` |

## Infrastructure

`docker-compose.yml` starts: Milvus 2.6.6 (port 19530), etcd, RustFS (S3-compatible object storage, replacing MinIO, ports 9000/9001), Attu web UI (port 8000), and the application itself (port 8080, `prod` profile). Milvus config references `MINIO_*` env vars pointing to RustFS (S3-compatible API).

```bash
# Full stack (Milvus + app)
docker-compose up -d

# App requires env var
export SILICONFLOW_API_KEY=your-key
docker-compose up -d
```

### Milvus Collection Schema

Auto-created on startup (`MilvusClientWrapper`): fields are `id` (Int64 PK, auto), `chunk_text` (VarChar 8192, analyzer enabled), `text_dense` (FloatVector 4096-dim, HNSW/COSINE), `text_sparse` (SparseFloatVector, SPARSE_INVERTED_INDEX/BM25 via built-in `bm25_fn` function), `doc_id` (VarChar 64), `source` (VarChar 256), `source_url` (VarChar 512).

SQLite (`schema.sql`, migrated on startup by `SQLiteConfig`): `sessions` (with `summary`), `messages` (with `citations`, `thinking`, `thinking_seconds`, `search_results`, `attachments`), `documents`, `knowledge_folders`, and `chunk_order(doc_id, milvus_id, position)` which preserves chunk display order when an edit assigns a new Milvus primary key. `ChunkOrderBackfill` backfills missing `chunk_order` rows from Milvus on startup, and `updateChunk` snapshots the pre-upsert id order for legacy documents. Document/folder names are limited to both character length limits and 250 UTF-8 bytes (Milvus `source` is VarChar(256) bytes); Milvus `source` writes are byte-truncated with `TextUtil.truncateUtf8`.

### Hybrid Search Pipeline

`HybridSearchService` performs dual recall:
1. **Dense recall** — `milvusService.search()` with embedding vector, top-k = `rag.denseRecallTopK` (default 20)
2. **Sparse BM25 recall** — `milvusService.bm25Search()` with raw query text, top-k = `rag.sparseRecallTopK` (default 20)
3. **RRF fusion** — Reciprocal Rank Fusion with `rag.rrfK` (default 60), keeping a candidate pool of `max(topK, rerankCandidateTopK)` (default 30) before reranking
4. **Rerank** — `RerankerService.rerank()` via SiliconFlow reranker API, returns top `rag.topK` (default 8) results; falls back to the fused order if the reranker errors or returns empty

An optional `filterExpr` (e.g. `doc_id in ["..."]` for chat attachments) is passed to both dense and BM25 recall; unfiltered searches use the 2-arg overloads.

## Production Features

### Profiles
- **default/dev**: Auth disabled, console logging, all actuator endpoints open
- **prod**: Auto-token auth enabled (generated on startup, logged to console), JSON structured logging, restricted actuator, CORS locked down

### Monitoring
- **Actuator**: `/actuator/health` (with Milvus + SiliconFlow dependency checks), `/actuator/prometheus`, `/actuator/info`
- **Custom health indicators**: `MilvusHealthIndicator` checks collection accessibility, `SiliconFlowHealthIndicator` does a lightweight embed call
- **Structured logging**: `logback-spring.xml` — JSON file output in prod (`logs/ragsprout.json`), console in dev. Log rotation: 100MB/30 days for JSON, 50MB/14 days for plain.

### Security
- **Auto-token auth**: On startup, `AuthTokenService` generates a random UUID token, persists to `data/auth-token.txt`, and logs it to console. `ApiKeyAuthFilter` validates `X-API-Key` header (or the HttpOnly `ragsprout_token` cookie set by `/api/auth/login` and `/api/auth/status` after a valid header) against this token when `security.api-key.enabled=true`. Token rotates on every restart.
- **Frontend auth flow**: `services/auth.ts` checks `GET /api/auth/status` on startup (skipped when `authEnabled=false`). If required, `LoginDialog` asks for the token; it is stored in localStorage and sent as `X-API-Key` on every request. Any 401 re-opens the login dialog.
- **Filter bypass**: Static resources (`/`, `/index.html`, `/static/**`, `/assets/**`, `/favicon*`), auth endpoints (`/api/auth/login`, `/api/auth/status`), and actuator/swagger paths bypass auth.
- **CORS**: `SecurityConfig` — configurable allowed origins per profile. Default: `*`. Prod: `${CORS_ALLOWED_ORIGINS:http://localhost:8090}`.
- **Request logging**: `RequestLoggingFilter` — generates/propagates `X-Correlation-Id`, logs request/response timing.

### Performance
- **Retry logic**: `SiliconFlowClient.executeWithRetry()` — exponential backoff starting at `siliconflow.retry-base-delay-ms` (default 1000ms, 1x/2x/4x) on all LLM calls (`embed`, all `chat` overloads, `chatWithMessages`, `chatWithTools`, `rerank`, `transcribe`, `vision`). Retries 408/429/5xx and I/O errors; 400/401/403/404 fail fast. Streaming calls retry transient failures up to 3 times only before any token/thinking is emitted.
- **Token usage**: stream requests include `stream_options.include_usage`; `RagResponse.usage` carries prompt/completion/total tokens and `RagPipeline` logs per-turn usage.
- **Error surface**: SSE `error` events map raw upstream failures (429/401/5xx/truncated stream/timeout) to concise Chinese messages and log the original exception.
- **SSE timeout**: configurable via `rag.stream-timeout-ms` (default 300000).

### API Documentation
- **Swagger UI**: `/swagger-ui.html`
- **OpenAPI spec**: `/v3/api-docs`
- **Security scheme**: API-Key header defined in OpenAPI spec

### Deployment
- **Dockerfile**: Multi-stage build (Maven builder → Alpine JRE). Non-root user, container-aware JVM.
- **docker-compose.yml**: App service with `depends_on: standalone (service_healthy)`, env vars for SiliconFlow API key, Milvus URI, profile.

## Frontend

React SPA under `frontend/`, adapted from [DeepSeek chat-demo](https://github.com/deepseek-ai/chat-demo)
(MIT). Built with rspack + TypeScript + CSS Modules. It keeps the chat-demo visual design,
Markdown/KaTeX/Mermaid rendering, light/dark themes, i18n and mobile layout, while the data
layer talks to the RagSprout backend.

```bash
cd frontend
pnpm install
pnpm dev      # rspack dev server on :8090, proxies /api and /actuator to :8080
pnpm build    # production build to frontend/dist/
pnpm type     # TypeScript typecheck
pnpm lint     # oxlint
```

### Tech Stack

- **React 18** + **Zustand** + **CSS Modules**
- **rspack** for bundling and the dev server
- **mdast/micromark** pipeline for Markdown with GFM, KaTeX math, Mermaid diagrams and Prism highlighting
- No Tailwind; all styles are co-located `*.module.css` files using the chat-demo design tokens

### Frontend Architecture

The original chat-demo UI is kept intact — every feature button (深度思考, 智能搜索,
语音输入, 文件附件, 朗读, 重新生成, 编辑提问, 分支切换, 历史导入/导出) is present.
Only the data layer is adapted to RagSprout, so future backend work can fill in the
features that are not yet wired.

```
frontend/src/
├── app/                  # App shell, theme, viewport hooks
├── components/
│   ├── auth/             # LoginDialog (access token)
│   ├── base/             # Button, Modal, Select, Toast, icons
│   ├── chatInput/        # ChatInput + attachments + voice + thinking/search toggles
│   ├── files/            # File card / preview helpers for attachments
│   ├── knowledge/        # KnowledgePage: document list -> dedicated master-detail chunk manager
│   ├── markdown/         # Markdown / code / math / mermaid renderers
│   ├── messages/         # MessageList, ReplyArea, branch switcher, read aloud
│   ├── search/           # Citation superscripts, hover cards, search panel
│   ├── session/          # SessionView, Welcome, MobileHeader
│   ├── settings/         # SettingsDialog: theme, language, voice, location, data, status
│   └── sider/            # Session list sidebar + knowledge/settings entries
├── i18n/                 # zh-CN / en-US messages
├── services/
│   ├── api/client.ts     # backend fetch + SSE → chat-demo stream events
│   ├── api/documents.ts  # knowledge base CRUD
│   ├── api/sse.ts        # SSE decoder / async generator
│   ├── attachments.ts    # attachment queue (local-only upload for now)
│   ├── auth.ts           # startup auth check, login
│   ├── chat/store.ts     # sessions, streaming, branches, drafts (original logic)
│   ├── chat/db.ts        # backend session list/load/delete + local file blobs
│   ├── chat/reply.ts     # stream event → message blocks
│   ├── speech/readAloud.ts # browser SpeechSynthesis read-aloud
│   └── settings.ts       # localStorage: token, locale, theme, sidebar
└── utils/                # id, clipboard, date formatting
```

### Backend Adapter Pattern

`services/api/client.ts` translates RagSprout's SSE protocol into the stream events
the original chat-demo store expects:

1. `streamMessage()` POSTs `{ question, sessionId, thinking, search, docIds? }` to `/api/rag/stream`; `docIds` collects the `file_id`s of document blocks in the last user message (chat attachments are uploaded to the knowledge base on attach via `/api/documents/upload`; images stay local-only).
2. Backend `search` events become `server_tool_use` + `web_search_tool_result` blocks,
   so the original search row ("已检索 N 个文档") and source-card panel render document
   hits; duplicate chunks from the same document are deduped by document URL.
3. Backend `thinking` events become a thinking content block (the Qwen3 reasoning
   stream); backend `token` events become text deltas on the following text block.
4. The `done` event's `RagResponse.citations` become `citations_delta` entries on the
   text block; `sourceUrl` (`/knowledge/{docId}/chunks`) is rewritten to the document
   download endpoint, so citation superscripts open the original file. Each citation
   carries `markerIndex` so inline `[n]` maps to the deduped document source number.
4. A final `message_delta` carries the session title (first question) followed by
   `message_stop`. If the backend only sends `done` (tool path without a tool call),
   the adapter emits `RagResponse.answer` as a text delta.
5. `services/chat/view.ts` rewrites inline `[n]` markers to `[citation:n]` so the
   original superscript/hover-card UI renders backend citations. Its
   `normalizeMarkdown()` also inserts the spaces Qwen often omits after headings and
   list markers (`###结论`, `1.内容`, `-内容`), so the CommonMark renderer formats them.
6. Document source URLs use `/api/documents/{docId}/preview` (inline, content type by
   extension) instead of `/download`, so clicking a source card opens the document in
   the browser rather than forcing a download.

Session persistence is backend-first: `chat/db.ts` maps `/api/rag/sessions` responses to
chat-demo's `Session` model, renames via `PUT`, deletes via `DELETE`, and keeps only
attachment blobs in IndexedDB. The store's original branch/draft/regenerate logic stays
client-side; messages are persisted by the backend during streaming.

### Feature Status

- **Wired**: text chat + streaming, deep thinking (Qwen3 `enable_thinking`,
  `reasoning_content` streamed as thinking events), smart search (document hits
  streamed as `search` events and rendered with the chat-demo source panel), citations,
  session list/history/rename/delete + session search, knowledge base upload / rename /
  move / copy / delete / chunk editing / re-index, unindexed badge + context-menu
  re-index action, image documents indexed through vision OCR and shown with chunk
  count / chunk manager / re-index like other docs, auto-title toast
  (`knowledgeUploadAutoRenamed`), chat attachments uploaded to the knowledge base and
  scoped retrieval via `docIds`, voice input (recorded WAV uploaded to
  `/api/speech/transcribe`), auth login, read aloud (browser TTS), history export,
  theme/language/voice settings.
- **Not wired**: history import (the button is disabled with an explanation; export
  works), images attached in chat remain local-only (chat attachment uploads skip
  vision; images must be uploaded to the knowledge base page to be OCR-indexed).

### Backend Additions for the Frontend

- `POST /api/rag/stream` accepts `thinking: true`; the knowledge path enables SiliconFlow
  Qwen3 `enable_thinking` and streams `reasoning_content` as `thinking` SSE events.
- `POST /api/rag/stream` accepts `search: true`; it forces the knowledge path and streams
  a `search` SSE event with `{query, results:[{docId,chunkId,name,sourceUrl,chunkText,
  score,uploadTime}]}`, enriched from the SQLite `documents` table.
- `POST /api/rag/stream` accepts `docIds: string[]`; non-empty `docIds` skip intent
  classification and scope dense/BM25 recall to the attached documents (fallback to
  global search when they return no hits).
- `PUT /api/rag/sessions/{sessionId}` — rename a session (`{ "title": "..." }`).
- Session titles keep the first user question instead of being overwritten by later turns.
- Session list returns `createdAt` alongside `lastTime` for chat-demo's grouped sidebar.
- `/api/rag/health` is auth-exempt; Settings → Service status reads it plus
  `/actuator/health` to show app, Milvus, SiliconFlow, SQLite and disk state.
- Streaming clarification replies are persisted to SQLite so they appear in history;
  interrupted streams persist the question and any partial answer/thinking already shown.
- Citation sources resolve the document name from SQLite `documents` (renames are reflected).
- `POST /api/documents/upload` returns 200 with `duplicate: true` and the existing document
  when content already exists, so chat attachments can reference an already-uploaded file.
- `POST /api/rag/stream` accepts `replaceLastTurn: true` (regenerate / edit latest question);
  the pipeline deletes the most recent persisted turn (SQLite `messages` + session memory)
  before saving the new one, so refreshing no longer duplicates questions/answers. The
  frontend sets it for regenerate, edit of the latest question (including a trailing
  user-only failed turn) and retryUserTurn() (Regenerate action on a trailing user message).
- `POST /api/rag/stream` accepts `attachments` metadata for the current user message;
  it is stored in `messages.attachments` and returned by `/api/rag/sessions/{id}/messages`,
  so attachment cards are restored after a page reload.
- `POST /api/speech/transcribe` proxies voice recordings to SiliconFlow ASR.
- `/@file-viewer` assets are served from `/vendor/...` (asset base URL is `/`). The knowledge
  viewer uses a single docked top toolbar for every format (PDF internal toolbar/navigation
  disabled), follows the app locale/theme, and resolves markdown relative image paths to
  matching knowledge-base documents via `/api/documents/{id}/preview` (auth cookie covers
  browser-native image requests).

## Config Properties

All `@ConfigurationProperties` classes under `config/` are auto-registered via `@ConfigurationPropertiesScan` on the application class. No `@Component` or `@EnableConfigurationProperties` needed on individual config classes — just `@Data` + `@ConfigurationProperties`.

- `siliconflow.*` — API key, base URL, model names (chat/embedding/reranker/transcription/vision), streamMaxTokens (2048), thinkingMaxTokens (8192), embeddingBatchSize (32), retryBaseDelayMs (1000), visionEnabled (true), visionModel (`Qwen/Qwen3-VL-8B-Instruct`), visionMaxTokens (1024)
- `milvus.*` — host, port, collection name, vector dimension
- `rag.*` — chunk size/overlap, top-k, denseRecallTopK, sparseRecallTopK, rrfK, rerankCandidateTopK (30), streamTimeoutMs (300000)
- `memory.*` — maxRounds, tokenThreshold, sessionTimeoutMinutes
- `rewrite.*` — enabled flag, model name
- `tool.*` — enabled flag, model name
- `intent.*` — enabled flag, model name, confidenceThreshold
- `security.api-key.*` — enabled flag only (token comes from `AuthTokenService`, not config)
- `cors.*` — allowed origins list
- `file.storage.*` — document storage path
