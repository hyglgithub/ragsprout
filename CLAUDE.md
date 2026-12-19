# CLAUDE.md

This file provides guidance to Claude Code (claude.ai/code) when working with code in this repository.

## Build & Test Commands

```bash
# Build (skip tests)
mvn clean package -DskipTests

# Run all tests
mvn test

# Run a single test class
mvn test -Dtest=RagServiceTest

# Run a single test method
mvn test -Dtest=RagServiceTest#testExecute

# Run the application
mvn spring-boot:run

# Run with dev profile (DEBUG logging)
mvn spring-boot:run -Dspring-boot.run.profiles=dev

# Fast local stack launcher (existing untracked start.sh, not in git)
bash start.sh            # ensure Docker/Milvus + backend jar (JDK 21, UTF-8 flags) + frontend + health check
bash start.sh status     # show Milvus / backend / frontend status
bash start.sh stop       # stop backend + frontend (containers stay up)
```

`start.sh` is a **local-only** launcher excluded via `.git/info/exclude` (do not `git add -f` it). It embeds local API keys, defaults `AGENT_MODEL=deepseek-ai/DeepSeek-V4.1-Flash`, starts the backend from `target/ragsprout-1.0.0-SNAPSHOT.jar` with `-Dfile.encoding=UTF-8 -Dsun.jnu.encoding=UTF-8` (required for Milvus BM25 with Chinese queries on Windows), and starts the frontend if needed.

Integration tests (`RagIntegrationTest`, `EndToEndTest`, `TestDataInitializer`, `ProductionFeaturesTest`, `RagSproutApplicationTests`) run under the `test` profile (`src/test/resources/application-test.yml`): isolated SQLite file `target/ragsprout-test.db`, storage under `target/test-data/`, Milvus collection `customer_service_chunks_test` and a test auth token path — they never touch the live database/collection. Live LLM tests need `SILICONFLOW_API_KEY` (RagIntegrationTest skips via `assumeTrue` when unset); `TestDataInitializer` deletes its own `faq-001` rows.

Agent eval (`AgentEvalTest`, manifest `eval/agent/manifest.json`, 5 fixed docs + 10 multi-hop/compare/aggregate/cross-source + knowledge/business tool-combo questions) is gated behind `-Deval.agent=true` and runs against isolated SQLite `target/kb-agent-eval.db` / Milvus collection `kb_eval_agent`:

```bash
set -a; source .env; set +a
mvn -q -o -Dtest=AgentEvalTest -Deval.agent=true test
```

It asserts per-question tool-call counts (multi-hop/compare/cross-source ≥2), answer phrase hits, citation→document mapping, expected tools, and writes `eval/reports/agent.{json,md}` including latency and token usage.

## Required Environment

- **Java 21**
- **Maven** (wrapper not included, use system `mvn`)
- **SILICONFLOW_API_KEY** — required for all LLM/embedding/rerank API calls
- **Docker** — for Milvus infrastructure (`docker-compose.yml` starts Milvus + etcd + RustFS + Attu)

## Architecture

Agentic RAG platform built on Spring Boot 3.2.5. Answers questions through a unified multi-step agent loop (tool calling) that retrieves knowledge-base chunks from Milvus, optionally searches the web via DeepSeek Search/Fetch APIs, and generates answers via SiliconFlow-hosted models.

Base package: `com.ragsprout.agent`. Runs on port 8080. Uses Lombok (`@Data`, `@RequiredArgsConstructor`, `@Slf4j`) throughout — no manual getters/setters/constructors. JSON serialization via Gson (not Jackson).

### Core Pipeline (Pi agent core)

The application is **agent-driven**: `RagService` is a thin facade delegating every `/api/rag/query` and `/api/rag/stream` call to `PiAgentService` (`com.ragsprout.agent.core`), the single execution core built on the vendored pi-agent-java runtime (`dev.pi.agent.AgentLoop` + `dev.pi.ai` streaming model API). The old hand-written `AgentService` loop, `FunctionCallService` and legacy RagPipeline intent routing have been removed.

1. **Session memory** — load conversation history (sliding window) + persisted summary; short-greeting fast path (`PiAgentSupport.isGreetingFastPath`) only when no `docIds` and `search=false`.
2. **Pi agent loop** (`PiAgentService` → `AgentLoop.agentLoop`): each request builds `Model` (provider `siliconflow`, `Models.API_OPENAI`, `reasoning(true)`, thinking → `ThinkingLevel.MEDIUM` + maxTokens 8192, else `OFF` + 2048; `OpenAiCompletions` local patch sends `enable_thinking` for SiliconFlow) and a fresh `AgentContext`/`AgentLoopConfig` (blocking loop runs asynchronously; per-request state, safe for concurrent requests).
   - **Native tools** (`core/tool`): `PiTool extends AgentTool` with `requiresWebSearch/readOnly/category` metadata; `PiToolCatalog` assembles per-request tools from `ToolRegistry` domain `ToolHandler` beans via `PiToolAdapter` (the only tool extension path) (JSON-Schema conversion, cancellation/web gate, truncation, structured `details`); `UseSkillTool` lets the model load skills. Web tools remain in runtime tools to reject forged calls with “联网搜索未开启” but `requestStreamFn` strips them from model-visible `Context.tools` when `search=false`.
   - **Skills** (`core/skill` + `src/main/resources/pi/skills/*/SKILL.md`): `PiSkillRegistry` loads SKILL.md frontmatter (`name/description/auto-load/allowed-tools`) from the single classpath location `classpath*:pi/skills/*/SKILL.md` (source: `src/main/resources/pi/skills/`; no external dir). Built-ins: `knowledge-qa` (auto-loaded RAG/citation/multi-hop playbook), `business-data`, `comparison-multihop`, `web-research` (hidden from catalog when `search=false`). System prompt = generic agent conventions + auto-loaded skill instructions + optional skill catalog (`use_skill` loads a skill's instructions into the tool result).
   - **Hooks** (`AgentLoopConfig`): `prepareNextTurn` clears tools and injects forced no-tool final prompt after `max-steps`; `transformContext` appends the “先…再…” multi-hop reminder and enforces `context-budget-chars` (oldest tool results truncated first); `afterToolCall` marks tool error results; `shouldStopAfterTurn` ends the forced final turn. Per-tool results are truncated to `tool-result-max-chars` (2000).
   - **Event bridge**: `MessageUpdate` Text/Thinking deltas → `onToken`/`onThinking` (final-round reasoning before content; intermediate tool-round reasoning attaches to the first step only); `ToolExecutionStart/End` → `AgentStep` running/success/error + `enrichStep` + `onSearch` ordered by `refIndex`; `MessageEnd` accumulates usage (input+cacheRead+cacheWrite / output) and errors; ERROR persists partial turn then surfaces `onError`; cancellation/ABORTED persists partial answer + steps and returns silently.
   - **Citations**: `SourceRegistry` is per-request; knowledge hits deduped by document/chunk and numbered `[refIndex]`; final answer normalized/parsed via `CitationService`; web/business results never get `[n]`.
   - **Output protocol**: SSE events unchanged — `thinking`, `search`, `step`, `token`, `done`, `error`; `StreamController` maps `RagService.StreamCallback` and flips cancel on timeout/error/completion/send failure.
3. **Persistence**: `messages.agent_steps` stores steps JSON (tool, args summary, status, duration, hits, `hitSources`, web sources, reasoning); merged knowledge hits reuse `messages.search_results`; interrupted turns set `messages.interrupted=1`; `replaceLastTurn` deletes previous turn including steps; cross-turn memory keeps only user question + final answer + thinking.

### Key Service Boundaries

- **`SiliconFlowClient`** — sole gateway to all SiliconFlow APIs (embed, chat, stream, rerank, tool calling, audio transcription, image vision). All external HTTP calls go through here via OkHttp. All non-stream calls go through `executeWithRetry()`: 408/429/5xx and network errors are retried 3 times with configurable backoff; other 4xx fail fast (`RagException.retryable`). Streaming calls retry transient failures only while no token/thinking has been emitted. Stream requests use `stream_options.include_usage` so the final chunk reports prompt/completion tokens. `vision()` posts OpenAI-compatible multimodal `content` (`image_url` data URL + text prompt) to `/chat/completions`.
- **`MilvusVectorClient`** (`integration`) — sole gateway to Milvus. Auto-creates collection with HNSW (dense) + SPARSE_INVERTED_INDEX (BM25) indexes on startup. Provides both `search()` (dense vector) and `bm25Search()` (sparse BM25 via Milvus built-in function), each with an optional filter expression. All reads use `ConsistencyLevel.STRONG`; writes do not call `flush()` (manual flush triggered Milvus's flush rate limiter and slowed uploads/deletes). `deleteByDocId`/`queryByDocId` validate doc ids against `[A-Za-z0-9_-]{1,64}` before building `doc_id == "..."` filters (rejects other ids with `INVALID_DOC_ID`); `queryByPrimaryKey` throws `CHUNK_NOT_FOUND` (404) for missing chunks.
- **`SessionMemoryService`** — sessions and messages persisted in SQLite (`data/ragsprout.db`, tables: `sessions`, `messages`, `documents`). `SummaryMemoryService` hydrates recent messages + the persisted summary from SQLite on cache miss, compresses older messages asynchronously (single daemon thread, per-session guard) when estimated tokens exceed `memory.tokenThreshold`, and persists the summary to `sessions.summary`. Deleting a session clears both SQLite rows (messages explicitly deleted) and the in-memory cache.
- **`PiAgentService`** — the single Pi agent core (vendored `dev.pi.agent.AgentLoop`): model streaming, parallel tool execution, skills, step events, citation registry, truncation/budget, cancellation and persistence. `RagService` exposes it for both `/api/rag/stream` and `/api/rag/query` (sync response includes `steps` and `webSources`).
- **`DeepSeekWebClient`** — sole gateway to DeepSeek Search/Fetch APIs (`POST {baseUrl}/tools/search` and `/tools/fetch`), using `DEEPSEEK_API_KEY` (default empty via `${DEEPSEEK_API_KEY:}`); retries 408/429/5xx/network up to `agent.web-search.max-retries`, maps 402→"联网搜索额度不足", never logs the key. Web tools are only reachable with request `search=true`.
- **`ToolContext` / `SourceRegistry`** — per-request execution context (original question, attachment `docIds`, web-enabled flag, citation registry) so concurrent requests are isolated.

### Tool Calling Pattern

Domain tools implement `ToolHandler` (`getDefinition()`, `execute(args)` and optional `execute(args, ToolContext)`, plus metadata `category()/readOnly()/requiresWebSearch()`); any `@Component ToolHandler` bean is auto-collected by `ToolRegistry` (no manual `@PostConstruct` registration), and the Pi core adapts them to native `PiTool` (`AgentTool`) through `PiToolCatalog` / `PiToolAdapter`. This is the single tool extension entry point (no provider SPI). `requiresWebSearch()` gates network tools per request (`search=true`). Registered domain tools: `search_knowledge`, `list_documents`, `read_document`, `get_chunk_context`, `web_search`, `fetch_url`, `getOrderStatus`, `getUserAnnualLeave`; plus native `use_skill` for model-initiated skill loading. Extension guide: `docs/EXTENDING.md`.

### Document Parsing & Chunking

`DocumentServiceImpl.parseDocument()` dispatches before Tika: `StructuredDocumentParser` (by extension) → `PdfDocumentParser` (by extension/magic bytes) → image recognition → Tika `AutoDetectParser` (10MB handler).

- **PDF** (`PdfDocumentParser`, PDFBox): extracts the text layer per page; pages with no/too-short/garbled text (e.g. broken font encoding) are rendered at 200 DPI and sent to `OcrService`; output is `text/plain`. Failure messages are explicit for encrypted/corrupt/empty PDFs.
- **OCR** (`OcrService` + `LocalOcrEngine`): local-first via Windows built-in `Windows.Media.Ocr` (PowerShell helper `src/main/resources/ocr/win-ocr.ps1`, batch with per-file error handling, image preprocessing: luminance grayscale + contrast stretch + upscale). Pages with < `ocr.min-page-chars` or meaningful chars below `ocr.sparse-vision-threshold` (default 30) fall back to SiliconFlow vision in a bounded 3-thread pool, capped at `ocr.max-vision-pages` (default 20) per document; sparse landscape pages (e.g. certificates/awards with ≤24 text lines and <500 meaningful chars, where Windows OCR misses large stylized glyphs) are also routed to vision fallback. `cleanOcrText` normalizes fullwidth alnum, CJK spacing, misread dashes/dots, dates and thousand separators. Parse metadata records `ocrPages` and `visionOcrPages`.
- **PPTX/PPTM/POTX/PPSX** (`StructuredDocumentParser`): POI `XMLSlideShow` → `# deckTitle` + `## slideTitle`, bullet hierarchy, tables, speaker notes (`> 备注：`), embedded picture OCR via `OcrService.recognizeEmbedded` (budget min(2, default)).
- **URL import** (`UrlImportService` + `UrlImportController`): `POST /api/documents/import-url` fetches one article URL with OkHttp (manual redirect validation, SSRF blocking of private/loopback/link-local/CGNAT hosts unless `url-import.allow-private-hosts=true`, size cap, charset detection UTF-8/GB18030), extracts the main content with Jsoup (WeChat `#js_content` selectors / readability scoring + noise removal), converts DOM to Markdown, saves it as a `.md` document with `import_url`/`import_time` and duplicate-by-URL/content idempotency.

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

### Async Processing & Reliability

- `AsyncDocumentService` + `AsyncDocumentController` + `AsyncUploadConfig` (`async-upload.*`: workers=3, queueCapacity=100, timeoutMinutes=10, watchdogIntervalSeconds=30). Upload/reindex acceptance sets `process_status=processing`, `process_stage=queued`, `process_progress=0`; the worker parses→chunks→embeds (batch-parallel in `EmbeddingServiceImpl`, global 4-thread pool)→inserts Milvus→saves `chunk_order`→atomically flips to `indexed` with `markIndexedIfProcessing` (conditional update prevents overwriting timeout/delete). Failures roll back new chunks (and restore old chunks on failed reindex), keep the original file for retry, and record a sanitized reason.
- SQLite `documents` adds `process_status`, `process_stage`, `process_progress`, `process_error`, `process_started_at`, `process_finished_at`, `file_size`. On startup `SQLiteConfig.recoverInterruptedProcessing` marks leftover `processing` rows `failed/interrupted` so they can be retried; a watchdog recycles tasks older than `timeoutMinutes` to `failed/timeout`.
- Metrics via Micrometer: `kb.async.tasks{result=success|failed|timeout|rejected}`, gauges `kb.async.queue.depth`, `kb.async.active.workers`, `kb.async.workers`; async logs prefix `[async-<docId>]` with stage/progress/elapsed/failure reason.
- Validation: blank question → 400 `INVALID_QUESTION`; >2000 chars → `INVALID_QUESTION` on both `/api/rag/query` and `/api/rag/stream`.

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
| POST | `/api/rag/query` | Synchronous RAG query (accepts `sessionId` plus the same optional `thinking`, `search`, `docIds`, `replaceLastTurn`, `attachments` fields as streaming); in agent mode returns `answer`, `citations`, `usage`, `intent: "agent"`, `steps`, `webSources` |
| POST | `/api/rag/stream` | SSE streaming RAG query; body `{question, sessionId, thinking, search, docIds, replaceLastTurn, attachments}` (`search=true` enables web search/fetch); events: `thinking`, `search` (one per successful knowledge-base tool call: `search_knowledge`, `read_document`, `get_chunk_context`), `step` (agent tool call status), `token`, `done` (adds `steps` + `webSources`), `error`; blank question returns 400 `INVALID_QUESTION` |
| GET | `/api/rag/health` | Health check |

### Documents (`DocumentController`)

| Method | Path | Description |
|--------|------|-------------|
| GET | `/api/documents` | List all documents |
| POST | `/api/documents/upload` | Synchronous upload (multipart; structured parsing / OCR, chunking + embedding); duplicate content returns 200 with the existing document (`duplicate: true`); generic filenames auto-rename and return `autoRenamed: true` + `originalName` |
| POST | `/api/documents/upload-async` | Upload immediately (stores file + placeholder row, returns `{id,status:"processing",stage,progress}`), parses/chunks/embeds/indexes in a bounded background pool; same duplicate/validation semantics |
| POST | `/api/documents/{docId}/reindex` | Synchronous re-parse/re-chunk/re-embed, replacing Milvus chunks (restores old chunks on failure) |
| POST | `/api/documents/{docId}/reindex-async` | Background reindex; rejects with `DOCUMENT_PROCESSING` while a task is running; records `processing/indexed/failed` state, stage, progress and error reason |
| GET | `/api/documents/{docId}/status` | Document status/metadata (`status`: processing/indexed/unindexed/failed, `stage`, `progress`, `error`, `fileSize`, chunkCount, importUrl/importedAt, startedAt/finishedAt) |
| POST | `/api/documents/batch-delete` | `{docIds:[...]}` → deletes files, Milvus chunks, chunk_order and SQLite rows; returns `{deleted,failedDocuments,status}` |
| POST | `/api/documents/batch-move` | `{docIds:[...], folderId}` → appends documents to target folder in order |
| POST | `/api/documents/batch-reindex` | `{docIds:[...]}` → starts async reindex for each, returns `{started,skipped,status}` |
| POST | `/api/documents/import-url` | `{url, folderId}` → imports a single article URL as a `.md` document |
| GET | `/api/documents/search` | Title (SQLite LIKE, wildcard escaped) + content search (BM25 + exact-keyword-filtered dense neighbours, title hits first, snippets for highlight) |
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
| POST | `/api/rag/sessions/batch-pin` | Pin/unpin sessions (`{sessionIds, pinned}`); pinned sessions are returned first by list and grouped at the top of the sidebar |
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

Auto-created on startup (`MilvusVectorClient`): fields are `id` (Int64 PK, auto), `chunk_text` (VarChar 8192, analyzer enabled), `text_dense` (FloatVector 4096-dim, HNSW/COSINE), `text_sparse` (SparseFloatVector, SPARSE_INVERTED_INDEX/BM25 via built-in `bm25_fn` function), `doc_id` (VarChar 64), `source` (VarChar 256), `source_url` (VarChar 512).

SQLite (`schema.sql`, migrated on startup by `SQLiteConfig`): `sessions` (with `summary`), `messages` (with `citations`, `thinking`, `thinking_seconds`, `search_results`, `attachments`, `agent_steps`, `interrupted`), `documents`, `knowledge_folders`, and `chunk_order(doc_id, milvus_id, position)` which preserves chunk display order when an edit assigns a new Milvus primary key. `/api/rag/sessions/{id}/messages` returns `agentSteps` for assistant messages so the frontend restores the execution-steps panel and web sources after refresh. `ChunkOrderBackfill` backfills missing `chunk_order` rows from Milvus on startup, and `updateChunk` snapshots the pre-upsert id order for legacy documents. Document/folder names are limited to both character length limits and 250 UTF-8 bytes (Milvus `source` is VarChar(256) bytes); Milvus `source` writes are byte-truncated with `TextUtil.truncateUtf8`.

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
- **Token usage**: stream requests include `stream_options.include_usage`; `RagResponse.usage` carries prompt/completion/total tokens and `RagService` logs per-turn usage.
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
│   ├── messages/         # MessageList, AgentStepsPanel, ReplyArea, branch switcher, read aloud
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
   original superscript/hover-card UI renders backend citations. Backend `step` events become
   `agent_step` blocks rendered by `AgentStepsPanel` (collapsible execution timeline, auto-collapsed
   after completion, expandable args/reasoning/web results/errors); `webSources` derived from those
   steps are shown as a separate "网页来源" source-card group, persisted via `agentSteps` in history. Its
   `normalizeMarkdown()` also inserts the spaces Qwen often omits after headings and
   list markers (`###结论`, `1.内容`, `-内容`), so the CommonMark renderer formats them.
6. Document source URLs use `/api/documents/{docId}/preview` (inline, content type by
   extension) instead of `/download`, so clicking a source card opens the document in
   the browser rather than forcing a download.

Session persistence is backend-first: `chat/db.ts` maps `/api/rag/sessions` responses to
chat-demo's `Session` model, renames via `PUT`, deletes via `DELETE`, and keeps only
attachment blobs in IndexedDB. The store's original branch/draft/regenerate logic stays
client-side; messages are persisted by the backend during streaming.

The right-side scroll index (`components/base/ScrollIndexNav.tsx`, shared by the chat
question nav and the chunk-manager slice index) has non-obvious active/scroll rules
(center-line detection with hysteresis, click pins the highlight in place, highlight walks
row by row back to the middle line, no list auto-scroll while expanded). See
`docs/superpowers/specs/2026-12-19-scroll-index-nav-design.md` before changing it.

### Feature Status

- **Wired**: text chat + streaming, unified agent loop with visible execution steps (tool rows, expandable args/reasoning/results/errors, persisted + restored on refresh), 联网搜索 toggle (`search=true` enables DeepSeek web search/fetch; disabled means no web tools), web source cards, deep thinking (Qwen3 `enable_thinking`,
  `reasoning_content` streamed as thinking events), smart search (document hits
  streamed as `search` events and rendered with the chat-demo source panel), citations,
  session list/history/rename/delete + session search, knowledge base upload / rename /
  move / copy / delete / chunk editing / re-index, unindexed badge + context-menu
  re-index action, image documents indexed through vision OCR and shown with chunk
  count / chunk manager / re-index like other docs, auto-title toast
  (`knowledgeUploadAutoRenamed`), chat attachments uploaded to the knowledge base and
  scoped retrieval via `docIds`, voice input (recorded WAV uploaded to
  `/api/speech/transcribe`), auth login, read aloud (browser TTS), history export,
  theme/language/voice settings, async document processing with progress/stage/error/retry,
  URL import dialog + original link metadata, batch multi-select (move/reindex/delete),
  legacy `.ppt/.pot/.pps/.odp` text fallback preview.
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
- `agent.*` — `enabled` (true; false falls back to legacy routed pipeline), `model` (default `Qwen/Qwen3-32B` via SiliconFlow, override with `AGENT_MODEL`; `deepseek-ai/DeepSeek-V4.1-Flash` was more stable in multi-step eval), `maxSteps` (6), `toolResultMaxChars` (2000), `contextBudgetChars` (30000); `agent.web-search.*` — `deepseek.baseUrl` (`https://api.deepseek.com/v1`), `deepseek.apiKey` (`${DEEPSEEK_API_KEY:}`), `timeoutMs` (10000), `defaultCount` (5), `maxCount` (10), `maxContentChars` (4000), `retryBaseDelayMs` (500), `maxRetries` (3). `application-test.yml` blanks the DeepSeek key and uses 1 ms retry delay.
- `security.api-key.*` — enabled flag only (token comes from `AuthTokenService`, not config)
- `cors.*` — allowed origins list
- `file.storage.*` — document storage path
- `ocr.*` — enabled, localEnabled, visionFallbackEnabled, maxVisionPages (20), minPageChars (20), sparseVisionThreshold (30), renderDpi (200), maxPages (300), maxChars (2000000), localLanguage (`zh-Hans-CN`), localTimeoutMs
- `url-import.*` — enabled, allowPrivateHosts (false; true in test), connectTimeoutMs (10000), readTimeoutMs (15000), maxRedirects (5), maxBytes (5MB), minContentChars (40)
- `async-upload.*` — enabled, workers (3), queueCapacity (100), timeoutMinutes (10), watchdogIntervalSeconds (30)
