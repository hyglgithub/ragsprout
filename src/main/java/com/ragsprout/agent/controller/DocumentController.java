package com.ragsprout.agent.controller;

import com.ragsprout.agent.client.MilvusClientWrapper;
import com.ragsprout.agent.config.RagConfig;
import com.ragsprout.agent.model.Chunk;
import com.ragsprout.agent.model.ParseResult;
import com.ragsprout.agent.repository.DocumentRepository;
import com.ragsprout.agent.service.document.ChunkService;
import com.ragsprout.agent.service.document.DocumentService;
import com.ragsprout.agent.service.document.DocumentTitleService;
import com.ragsprout.agent.service.document.FileStorageService;
import com.ragsprout.agent.service.embedding.EmbeddingService;
import com.ragsprout.agent.service.knowledge.KnowledgeSearchService;
import com.ragsprout.agent.service.knowledge.KnowledgeService;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.core.io.Resource;
import org.springframework.http.ContentDisposition;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.multipart.MultipartFile;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.*;

@Slf4j
@RestController
@RequestMapping("/api/documents")
@RequiredArgsConstructor
@Tag(name = "Documents", description = "Knowledge base document management")
public class DocumentController {

    private final DocumentService documentService;
    private final ChunkService chunkService;
    private final EmbeddingService embeddingService;
    private final MilvusClientWrapper milvusClient;
    private final DocumentRepository documentRepository;
    private final RagConfig ragConfig;
    private final FileStorageService fileStorageService;
    private final KnowledgeService knowledgeService;
    private final KnowledgeSearchService knowledgeSearchService;

    @GetMapping
    @Operation(summary = "List all documents")
    public ResponseEntity<Map<String, Object>> listDocuments() {
        List<Map<String, Object>> rows = documentRepository.findAll();

        List<Map<String, Object>> documents = new ArrayList<>();
        for (Map<String, Object> row : rows) {
            documents.add(knowledgeService.toDocInfo(row));
        }

        return ResponseEntity.ok(Map.of("documents", documents));
    }

    @PostMapping("/upload")
    @Operation(summary = "Upload a document to the knowledge base")
    public ResponseEntity<Map<String, Object>> uploadDocument(
            @RequestParam("file") MultipartFile file,
            @RequestParam(value = "source", required = false) String source,
            @RequestParam(value = "folderId", required = false) String folderId) {

        String targetFolderId = folderId == null || folderId.isBlank() ? null : folderId;
        if (targetFolderId != null) {
            knowledgeService.requireFolder(targetFolderId);
        }

        String docId = UUID.randomUUID().toString();
        String fileName = file.getOriginalFilename();
        if (fileName == null || fileName.isBlank()) {
            fileName = "file";
        }
        if (source == null || source.isEmpty()) {
            source = "用户上传";
        }
        if (fileName.length() > 255 || fileName.getBytes(StandardCharsets.UTF_8).length > MAX_NAME_BYTES) {
            Map<String, Object> error = new LinkedHashMap<>();
            error.put("error", "INVALID_NAME");
            error.put("errorMessage", "文件名过长（最多 255 个字符且不超过 250 字节）");
            return ResponseEntity.badRequest().body(error);
        }

        log.info("Uploading document: {} (docId={}, folderId={})", fileName, docId, targetFolderId);

        // Step 0: Compute file hash and check for duplicates
        String fileHash;
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            byte[] hashBytes = md.digest(file.getBytes());
            StringBuilder sb = new StringBuilder();
            for (byte b : hashBytes) {
                sb.append(String.format("%02x", b));
            }
            fileHash = sb.toString();
        } catch (Exception e) {
            return ResponseEntity.internalServerError().body(Map.of(
                    "error", "HASH_ERROR",
                    "message", "Failed to compute file hash"
            ));
        }

        Map<String, Object> existing = documentRepository.findByHash(fileHash);
        if (existing != null) {
            // 重复上传按幂等处理：返回已有文档信息，便于聊天附件等场景直接引用该文档
            int existingChunks = existing.get("chunk_count") instanceof Number n ? n.intValue() : 0;
            Map<String, Object> duplicate = new LinkedHashMap<>();
            duplicate.put("id", existing.get("doc_id"));
            duplicate.put("name", existing.get("name"));
            duplicate.put("source", existing.get("source"));
            duplicate.put("uploadTime", existing.get("upload_time"));
            duplicate.put("chunkCount", existingChunks);
            duplicate.put("folderId", existing.get("folder_id"));
            duplicate.put("sortOrder", existing.get("sort_order") instanceof Number n ? n.intValue() : 0);
            duplicate.put("indexed", existingChunks > 0);
            duplicate.put("duplicate", true);
            duplicate.put("warning", "文件已存在，已定位到原文档");
            return ResponseEntity.ok(duplicate);
        }

        // Step 1-4: Prepare parse, chunk and embeddings first (no side effects yet).
        // 解析失败或没有可用文本不阻塞上传：原文件照常保存，只是不参与检索。
        boolean indexed = false;
        int chunkCount = 0;
        String warning = null;
        String originalName = fileName;
        String effectiveName = fileName;
        boolean autoRenamed = false;
        List<Map<String, Object>> rows = new ArrayList<>();
        ParseResult parseResult = documentService.parseFile(file);
        if (!parseResult.isSuccess()) {
            warning = "已保存原文件，但未能解析文档内容，暂不参与知识库检索";
            log.info("Document {} not indexed: {}", fileName, parseResult.getErrorMessage());
        } else {
            // 默认/无意义文件名：用解析出的标题（Word 标题、工作表名、图片识别标题、Markdown 首标题）自动命名
            String suggestedTitle = parseResult.getMetadata() != null
                    ? parseResult.getMetadata().get("suggestedTitle") : null;
            if (suggestedTitle == null && parseResult.getMimeType() != null
                    && com.ragsprout.agent.util.TextUtil.isMarkdown(parseResult.getMimeType())) {
                suggestedTitle = DocumentTitleService.extractHeading(parseResult.getContent());
            }
            String resolvedName = DocumentTitleService.resolveName(fileName, suggestedTitle);
            if (resolvedName != null && !resolvedName.equals(fileName)) {
                effectiveName = resolvedName;
                autoRenamed = true;
                log.info("Auto-renamed document {} -> {}", originalName, effectiveName);
            }
            String contentToChunk = parseResult.getContent();
            if (autoRenamed) {
                // 结构化 Markdown 首行 / 图片描述首行的原文件名同步替换，避免切片仍显示默认名
                contentToChunk = renameContentReferences(contentToChunk, originalName, effectiveName);
            }
            List<Chunk> chunks = chunkService.chunkText(
                    contentToChunk,
                    ragConfig.getChunkSize(),
                    ragConfig.getChunkOverlap(),
                    source,
                    parseResult.getMimeType()
            );
            if (chunks.isEmpty()) {
                warning = "已保存原文件，但未提取到有效文本，暂不参与知识库检索";
            } else {
                List<String> texts = chunks.stream().map(Chunk::getContent).toList();
                List<double[]> embeddings = embeddingService.embedBatch(texts);

                String sourceUrl = "/knowledge/" + docId + "/chunks";
                for (int i = 0; i < chunks.size(); i++) {
                    Chunk chunk = chunks.get(i);
                    Map<String, Object> row = new HashMap<>();
                    row.put("chunk_text", chunk.getContent());
                    row.put("text_dense", embeddings.get(i));
                    row.put("doc_id", docId);
                    row.put("source", com.ragsprout.agent.util.TextUtil.truncateUtf8(effectiveName, MAX_NAME_BYTES));
                    row.put("source_url", sourceUrl);
                    rows.add(row);
                }
                chunkCount = chunks.size();
                indexed = true;
            }
        }

        // Step 5-6: Persist file -> Milvus chunks -> SQLite metadata, rolling back
        // earlier writes if a later step fails so the three stores stay consistent.
        String filePath = null;
        boolean milvusInserted = false;
        try {
            filePath = fileStorageService.store(docId, fileName, file.getBytes());
            if (indexed) {
                milvusClient.insert(rows);
                milvusInserted = true;
                documentRepository.saveChunkOrder(docId, sortedChunkIds(docId));
            }
            int sortOrder = knowledgeService.nextTopSortOrder(targetFolderId);
            documentRepository.save(docId, effectiveName, source, chunkCount, fileHash, filePath, targetFolderId, sortOrder);
            try {
                documentRepository.updateFileSize(docId, file.getSize());
            } catch (Exception ignored) {
                // 文件大小仅用于展示，失败不影响上传
            }

            log.info("Document uploaded: {} ({} chunks, indexed={})", effectiveName, chunkCount, indexed);

            Map<String, Object> result = new LinkedHashMap<>();
            result.put("id", docId);
            result.put("name", effectiveName);
            result.put("source", source);
            result.put("uploadTime", java.time.LocalDateTime.now().toString());
            result.put("chunkCount", chunkCount);
            result.put("folderId", targetFolderId);
            result.put("sortOrder", sortOrder);
            result.put("indexed", indexed);
            if (autoRenamed) {
                result.put("originalName", originalName);
                result.put("autoRenamed", true);
            }
            if (warning != null) {
                result.put("warning", warning);
            }

            return ResponseEntity.ok(result);
        } catch (Exception e) {
            log.error("Failed to save uploaded document: {}", fileName, e);
            if (milvusInserted) {
                try {
                    milvusClient.deleteByDocId(docId);
                } catch (Exception cleanupError) {
                    log.warn("Failed to roll back Milvus chunks for {}: {}", docId, cleanupError.getMessage());
                }
            }
            try {
                documentRepository.deleteChunkOrder(docId);
            } catch (Exception cleanupError) {
                log.warn("Failed to roll back chunk order for {}: {}", docId, cleanupError.getMessage());
            }
            if (filePath != null) {
                try {
                    fileStorageService.delete(filePath);
                } catch (Exception cleanupError) {
                    log.warn("Failed to roll back stored file for {}: {}", docId, cleanupError.getMessage());
                }
            }
            return ResponseEntity.internalServerError().body(Map.of(
                    "error", "UPLOAD_FAILED",
                    "message", "Failed to save document: " + e.getMessage()
            ));
        }
    }

    @PostMapping("/{docId}/reindex")
    @Operation(summary = "Re-parse, chunk and embed a stored document")
    public ResponseEntity<Map<String, Object>> reindexDocument(@PathVariable String docId) {
        Map<String, Object> document = knowledgeService.requireDocument(docId);
        String fileName = document.get("name") != null ? String.valueOf(document.get("name")) : docId;
        String source = document.get("source") != null ? String.valueOf(document.get("source")) : "用户上传";
        String filePath = (String) document.get("file_path");
        if (filePath == null || filePath.isEmpty()) {
            throw new com.ragsprout.agent.exception.RagException(
                    "FILE_NOT_FOUND", "文档缺少原始文件，无法重新索引");
        }
        byte[] bytes;
        try {
            bytes = fileStorageService.readBytes(filePath);
        } catch (com.ragsprout.agent.exception.RagException e) {
            throw new com.ragsprout.agent.exception.RagException(
                    "FILE_NOT_FOUND", "原文档文件不存在或无法读取，无法重新索引");
        }

        // 先完成解析、切块与向量化（失败时不触碰现有索引）
        ParseResult parseResult = documentService.parseDocument(fileName, bytes);
        if (!parseResult.isSuccess()) {
            throw new com.ragsprout.agent.exception.RagException.DocumentParseException(
                    "文档解析失败：" + parseResult.getErrorMessage());
        }
        // 重新索引时若当前仍是默认/无意义文件名，同样按新解析结果自动命名（失败恢复路径）
        String suggestedTitle = parseResult.getMetadata() != null
                ? parseResult.getMetadata().get("suggestedTitle") : null;
        if (suggestedTitle == null && com.ragsprout.agent.util.TextUtil.isMarkdown(parseResult.getMimeType())) {
            suggestedTitle = DocumentTitleService.extractHeading(parseResult.getContent());
        }
        String resolvedName = DocumentTitleService.resolveName(fileName, suggestedTitle);
        String effectiveName = fileName;
        boolean autoRenamed = false;
        if (resolvedName != null && !resolvedName.equals(fileName)) {
            effectiveName = resolvedName;
            autoRenamed = true;
        }
        String contentToChunk = autoRenamed
                ? renameContentReferences(parseResult.getContent(), fileName, effectiveName)
                : parseResult.getContent();
        List<Chunk> chunks = chunkService.chunkText(
                contentToChunk,
                ragConfig.getChunkSize(),
                ragConfig.getChunkOverlap(),
                source,
                parseResult.getMimeType()
        );
        if (chunks.isEmpty()) {
            throw new com.ragsprout.agent.exception.RagException.DocumentParseException(
                    "未从文档中提取到有效文本");
        }
        List<String> texts = chunks.stream().map(Chunk::getContent).toList();
        List<double[]> embeddings = embeddingService.embedBatch(texts);

        String sourceUrl = "/knowledge/" + docId + "/chunks";
        List<Map<String, Object>> rows = new ArrayList<>();
        for (int i = 0; i < chunks.size(); i++) {
            Map<String, Object> row = new HashMap<>();
            row.put("chunk_text", chunks.get(i).getContent());
            row.put("text_dense", embeddings.get(i));
            row.put("doc_id", docId);
            row.put("source", com.ragsprout.agent.util.TextUtil.truncateUtf8(effectiveName, MAX_NAME_BYTES));
            row.put("source_url", sourceUrl);
            rows.add(row);
        }

        // 替换旧切片；写入失败时尽力恢复旧切片
        var oldChunks = milvusClient.queryByDocId(docId);
        milvusClient.deleteByDocId(docId);
        try {
            milvusClient.insert(rows);
        } catch (Exception e) {
            restoreOldChunks(docId, oldChunks);
            throw new com.ragsprout.agent.exception.RagException(
                    "REINDEX_FAILED", "写入向量库失败：" + e.getMessage(), e);
        }
        documentRepository.updateChunkCount(docId, rows.size());
        documentRepository.saveChunkOrder(docId, sortedChunkIds(docId));
        if (autoRenamed) {
            documentRepository.updateName(docId, effectiveName);
            log.info("Auto-renamed document on reindex: {} -> {}", fileName, effectiveName);
        }
        log.info("Re-indexed document {} ({} chunks, indexed={})", docId, rows.size(), true);

        Map<String, Object> result = new LinkedHashMap<>();
        result.put("id", docId);
        result.put("name", effectiveName);
        result.put("indexed", true);
        result.put("chunkCount", rows.size());
        if (autoRenamed) {
            result.put("originalName", fileName);
            result.put("autoRenamed", true);
        }
        return ResponseEntity.ok(result);
    }

    private void restoreOldChunks(String docId,
                                  List<io.milvus.v2.service.vector.response.QueryResp.QueryResult> oldChunks) {
        if (oldChunks == null || oldChunks.isEmpty()) {
            return;
        }
        try {
            List<String> texts = new ArrayList<>();
            List<Map<String, Object>> metas = new ArrayList<>();
            for (var old : oldChunks) {
                Map<String, Object> entity = old.getEntity();
                if (entity == null || entity.get("chunk_text") == null) {
                    continue;
                }
                texts.add(String.valueOf(entity.get("chunk_text")));
                metas.add(entity);
            }
            if (texts.isEmpty()) {
                return;
            }
            List<double[]> embeddings = embeddingService.embedBatch(texts);
            List<Map<String, Object>> restoreRows = new ArrayList<>();
            for (int i = 0; i < texts.size(); i++) {
                Map<String, Object> entity = metas.get(i);
                Map<String, Object> row = new HashMap<>();
                row.put("chunk_text", texts.get(i));
                row.put("text_dense", embeddings.get(i));
                row.put("doc_id", docId);
                row.put("source", entity.get("source") != null
                        ? String.valueOf(entity.get("source")) : docId);
                row.put("source_url", entity.get("source_url") != null
                        ? String.valueOf(entity.get("source_url")) : "/knowledge/" + docId + "/chunks");
                restoreRows.add(row);
            }
            milvusClient.insert(restoreRows);
            documentRepository.saveChunkOrder(docId, sortedChunkIds(docId));
            log.warn("Restored {} previous chunks for {} after failed re-index", restoreRows.size(), docId);
        } catch (Exception e) {
            log.error("Failed to restore previous chunks for {}: {}", docId, e.getMessage());
        }
    }

    @PostMapping("/batch-delete")
    @Operation(summary = "Delete multiple documents and their chunks")
    public ResponseEntity<Map<String, Object>> batchDelete(@RequestBody Map<String, Object> body) {
        return ResponseEntity.ok(knowledgeService.batchDeleteDocuments(parseDocIds(body.get("docIds"))));
    }

    @PostMapping("/batch-move")
    @Operation(summary = "Move multiple documents to a folder")
    public ResponseEntity<Map<String, Object>> batchMove(@RequestBody Map<String, Object> body) {
        Object folderRaw = body.get("folderId");
        String folderId = folderRaw == null || String.valueOf(folderRaw).isBlank()
                ? null : String.valueOf(folderRaw);
        return ResponseEntity.ok(knowledgeService.batchMoveDocuments(parseDocIds(body.get("docIds")), folderId));
    }

    private static List<String> parseDocIds(Object raw) {
        if (!(raw instanceof List<?> list)) {
            return List.of();
        }
        LinkedHashSet<String> ids = new LinkedHashSet<>();
        for (Object item : list) {
            if (item != null && !String.valueOf(item).isBlank()) {
                ids.add(String.valueOf(item));
            }
        }
        return new ArrayList<>(ids);
    }

    @PatchMapping("/{docId}")
    @Operation(summary = "Rename a document")
    public ResponseEntity<Map<String, Object>> renameDocument(
            @PathVariable String docId,
            @RequestBody Map<String, Object> body) {
        Object name = body.get("name");
        return ResponseEntity.ok(knowledgeService.renameDocument(docId, name == null ? null : name.toString()));
    }

    @PutMapping("/{docId}/location")
    @Operation(summary = "Move or reorder a document within a folder")
    public ResponseEntity<Map<String, Object>> moveDocument(
            @PathVariable String docId,
            @RequestBody Map<String, Object> body) {
        Object folder = body.get("folderId");
        String folderId = folder == null || folder.toString().isBlank() ? null : folder.toString();
        int position = body.get("position") instanceof Number n ? n.intValue() : 0;
        return ResponseEntity.ok(knowledgeService.moveDocument(docId, folderId, position));
    }

    @PostMapping("/{docId}/copy")
    @Operation(summary = "Copy a document (file only, no re-indexing)")
    public ResponseEntity<Map<String, Object>> copyDocument(
            @PathVariable String docId,
            @RequestBody(required = false) Map<String, Object> body) {
        Map<String, Object> request = body == null ? Map.of() : body;
        Object folder = request.get("folderId");
        String folderId = folder == null || folder.toString().isBlank() ? null : folder.toString();
        Integer position = request.get("position") instanceof Number n ? n.intValue() : null;
        return ResponseEntity.ok(knowledgeService.copyDocument(docId, folderId, position));
    }

    @GetMapping("/search")
    @Operation(summary = "Search documents by title and content")
    public ResponseEntity<Map<String, Object>> searchDocuments(
            @RequestParam("q") String query,
            @RequestParam(value = "limit", defaultValue = "20") int limit) {
        return ResponseEntity.ok(knowledgeSearchService.search(query, limit));
    }

    @GetMapping("/{docId}/download")
    @Operation(summary = "Download original document file")
    public ResponseEntity<Resource> downloadDocument(@PathVariable String docId) {
        String filePath = documentRepository.findFilePath(docId);
        if (filePath == null || filePath.isEmpty()) {
            return ResponseEntity.notFound().build();
        }
        Resource resource = fileStorageService.load(filePath);
        String fileName = displayName(docId, filePath);

        return ResponseEntity.ok()
                .contentType(MediaType.APPLICATION_OCTET_STREAM)
                .header(HttpHeaders.CONTENT_DISPOSITION,
                        ContentDisposition.attachment()
                                .filename(fileName, StandardCharsets.UTF_8)
                                .build()
                                .toString())
                .body(resource);
    }

    @GetMapping("/{docId}/preview")
    @Operation(summary = "Preview document file (inline)")
    public ResponseEntity<Resource> previewDocument(@PathVariable String docId) {
        String filePath = documentRepository.findFilePath(docId);
        if (filePath == null || filePath.isEmpty()) {
            return ResponseEntity.notFound().build();
        }
        Resource resource = fileStorageService.load(filePath);
        String fileName = displayName(docId, filePath);

        return ResponseEntity.ok()
                .contentType(previewMediaType(fileName))
                .header(HttpHeaders.CONTENT_DISPOSITION,
                        ContentDisposition.inline()
                                .filename(fileName, StandardCharsets.UTF_8)
                                .build()
                                .toString())
                .header("X-Content-Type-Options", "nosniff")
                .body(resource);
    }

    /** 展示 / 下载时优先使用文档记录中的名称（支持重命名），缺失时退回磁盘文件名。 */
    private String displayName(String docId, String filePath) {
        String name = documentRepository.findNameByDocId(docId);
        if (name != null && !name.isBlank()) {
            return name;
        }
        return filePath.substring(filePath.lastIndexOf('/') + 1);
    }

    /** 浏览器内联预览：PDF 交给内置阅读器，文本类按纯文本展示，其他格式退回下载。 */
    private MediaType previewMediaType(String fileName) {
        String ext = "";
        int dot = fileName.lastIndexOf('.');
        if (dot >= 0 && dot < fileName.length() - 1) {
            ext = fileName.substring(dot + 1).toLowerCase();
        }
        return switch (ext) {
            case "pdf" -> MediaType.APPLICATION_PDF;
            case "md", "markdown", "txt", "log", "csv", "json", "xml", "html", "htm" ->
                    new MediaType("text", "plain", StandardCharsets.UTF_8);
            default -> MediaType.APPLICATION_OCTET_STREAM;
        };
    }

    @GetMapping("/{docId}/chunks")
    @Operation(summary = "Get all chunks for a document")
    public ResponseEntity<Map<String, Object>> getChunks(@PathVariable String docId) {
        // 顺序优先使用 SQLite 记录的顺序（编辑切片会生成新主键，不能按主键推断位置），
        // 未记录的切片按主键升序追加在后
        var results = new ArrayList<>(milvusClient.queryByDocId(docId));
        Map<Long, io.milvus.v2.service.vector.response.QueryResp.QueryResult> byId =
                new LinkedHashMap<>();
        for (var result : results) {
            Object rawId = result.getEntity() != null ? result.getEntity().get("id") : null;
            if (rawId == null) {
                continue;
            }
            try {
                byId.put(Long.parseLong(String.valueOf(rawId)), result);
            } catch (NumberFormatException ignored) {
                // 忽略异常主键
            }
        }
        List<io.milvus.v2.service.vector.response.QueryResp.QueryResult> ordered =
                new ArrayList<>();
        for (Long savedId : documentRepository.findChunkOrder(docId)) {
            var result = byId.remove(savedId);
            if (result != null) {
                ordered.add(result);
            }
        }
        List<Long> remainingIds = new ArrayList<>(byId.keySet());
        remainingIds.sort(Long::compareTo);
        for (Long id : remainingIds) {
            ordered.add(byId.get(id));
        }

        List<Map<String, Object>> chunks = new ArrayList<>();
        for (int i = 0; i < ordered.size(); i++) {
            var result = ordered.get(i);
            Map<String, Object> chunk = new LinkedHashMap<>();
            var entity = result.getEntity();
            chunk.put("milvusId", String.valueOf(entity.get("id")));
            chunk.put("chunkText", entity.get("chunk_text"));
            chunk.put("chunkIndex", i);
            chunk.put("source", entity.get("source"));
            chunks.add(chunk);
        }

        return ResponseEntity.ok(Map.of("chunks", chunks));
    }

    /** Milvus chunk_text 是 VarChar(8192)，按 UTF-8 字节留出余量 */
    static final int MAX_CHUNK_BYTES = 8000;
    /** Milvus source 字段是 VarChar(256) 字节，文件名按 UTF-8 字节留出余量 */
    static final int MAX_NAME_BYTES = 250;

    private static long parseChunkId(String raw) {
        try {
            return Long.parseLong(raw);
        } catch (NumberFormatException e) {
            throw new com.ragsprout.agent.exception.RagException("INVALID_CHUNK_ID", "无效的切片 ID");
        }
    }

    private static boolean isChunkTooLong(String text) {
        return text.getBytes(StandardCharsets.UTF_8).length > MAX_CHUNK_BYTES;
    }

    private static Map<String, String> chunkError(String code, String message) {
        Map<String, String> body = new LinkedHashMap<>();
        body.put("error", code);
        body.put("errorMessage", message);
        return body;
    }

    @DeleteMapping("/chunks/{milvusId}")
    @Operation(summary = "Delete a single chunk")
    public ResponseEntity<Map<String, String>> deleteChunk(
            @PathVariable String milvusId,
            @RequestParam(required = false) String docId) {
        long id = parseChunkId(milvusId);
        // 确认切片存在，避免重复删除导致 chunk_count 漂移；计数以切片真实归属文档为准
        Map<String, Object> entity = milvusClient.queryByPrimaryKey(id);
        milvusClient.deleteByPrimaryKey(id);
        String ownerDocId = entity != null && entity.get("doc_id") != null
                ? String.valueOf(entity.get("doc_id")) : docId;
        if (ownerDocId != null && !ownerDocId.isBlank()) {
            documentRepository.decrementChunkCount(ownerDocId);
            documentRepository.removeChunkFromOrder(ownerDocId, id);
        }
        return ResponseEntity.ok(Map.of("status", "ok"));
    }

    @PutMapping("/chunks/{milvusId}")
    @Operation(summary = "Update a chunk's text and re-embed")
    public ResponseEntity<Map<String, String>> updateChunk(
            @PathVariable String milvusId,
            @RequestBody Map<String, String> body) {
        String newText = body.get("text");
        if (newText == null || newText.isBlank()) {
            return ResponseEntity.badRequest().body(chunkError("INVALID_TEXT", "text is required"));
        }
        if (isChunkTooLong(newText)) {
            return ResponseEntity.badRequest().body(chunkError(
                    "CHUNK_TOO_LONG", "切片内容过长，请拆分为更短的片段"));
        }
        long id = parseChunkId(milvusId);

        Map<String, Object> oldEntity = milvusClient.queryByPrimaryKey(id);
        Object oldDocId = oldEntity != null ? oldEntity.get("doc_id") : null;
        String ownerDocId = oldDocId != null ? String.valueOf(oldDocId) : null;
        // 旧文档可能还没有 chunk_order 记录：必须在 upsert 之前按当前主键顺序建立顺序表，
        // 否则更新后旧主键消失，无法把新主键放回原位置
        List<Long> order = null;
        if (ownerDocId != null) {
            order = new ArrayList<>(documentRepository.findChunkOrder(ownerDocId));
            if (order.isEmpty()) {
                order = new ArrayList<>(sortedChunkIds(ownerDocId));
            }
        }
        List<double[]> embeddings = embeddingService.embedBatch(List.of(newText));
        float[] vector = toFloatArray(embeddings.get(0));
        long newId = milvusClient.updateByPrimaryKey(id, newText, vector);

        // 编辑后主键变化：在原位置替换主键，保持切片显示顺序不变
        if (ownerDocId != null && order != null) {
            if (order.contains(id)) {
                order.replaceAll(existing -> existing == id ? newId : existing);
                documentRepository.saveChunkOrder(ownerDocId, order);
            } else {
                documentRepository.replaceChunkInOrder(ownerDocId, id, newId);
            }
        }

        Map<String, String> result = new LinkedHashMap<>();
        result.put("status", "ok");
        result.put("milvusId", String.valueOf(newId));
        return ResponseEntity.ok(result);
    }

    @PostMapping("/{docId}/chunks")
    @Operation(summary = "Add a new chunk to a document")
    public ResponseEntity<Map<String, Object>> addChunk(
            @PathVariable String docId,
            @RequestBody Map<String, String> body) {
        String text = body.get("text");
        if (text == null || text.isBlank()) {
            Map<String, Object> error = new LinkedHashMap<>();
            error.put("error", "text is required");
            return ResponseEntity.badRequest().body(error);
        }
        if (isChunkTooLong(text)) {
            Map<String, Object> error = new LinkedHashMap<>();
            error.put("error", "CHUNK_TOO_LONG");
            error.put("errorMessage", "切片内容过长，请拆分为更短的片段");
            return ResponseEntity.badRequest().body(error);
        }

        Map<String, Object> document = knowledgeService.requireDocument(docId);
        String source = document.get("name") != null ? String.valueOf(document.get("name")) : docId;

        List<double[]> embeddings = embeddingService.embedBatch(List.of(text));
        float[] vector = toFloatArray(embeddings.get(0));

        Map<String, Object> row = new HashMap<>();
        row.put("chunk_text", text);
        row.put("text_dense", vector);
        row.put("doc_id", docId);
        row.put("source", com.ragsprout.agent.util.TextUtil.truncateUtf8(source, MAX_NAME_BYTES));
        row.put("source_url", "/knowledge/" + docId + "/chunks");
        milvusClient.insert(List.of(row));

        documentRepository.incrementChunkCount(docId);
        // 新切片追加到文档顺序末尾
        List<Long> existingOrder = documentRepository.findChunkOrder(docId);
        List<Long> freshIds = new ArrayList<>();
        for (Long currentId : sortedChunkIds(docId)) {
            if (!existingOrder.contains(currentId)) {
                freshIds.add(currentId);
            }
        }
        documentRepository.appendChunksToOrder(docId, freshIds);

        return ResponseEntity.ok(Map.of("status", "ok"));
    }

    /** 查询文档当前所有切片主键，按主键升序（新插入的切片主键更大） */
    private List<Long> sortedChunkIds(String docId) {
        List<Long> ids = new ArrayList<>();
        var results = milvusClient.queryByDocId(docId);
        if (results == null) {
            return ids;
        }
        for (var result : results) {
            Object rawId = result.getEntity() != null ? result.getEntity().get("id") : null;
            if (rawId == null) {
                continue;
            }
            try {
                ids.add(Long.parseLong(String.valueOf(rawId)));
            } catch (NumberFormatException ignored) {
                // 忽略异常主键
            }
        }
        ids.sort(Long::compareTo);
        return ids;
    }

    @DeleteMapping("/{docId}")
    @Operation(summary = "Delete a document and its chunks")
    public ResponseEntity<Map<String, String>> deleteDocument(@PathVariable String docId) {
        log.info("Deleting document: {}", docId);

        // Delete from Milvus
        milvusClient.deleteByDocId(docId);

        // Delete stored files
        String filePath = documentRepository.findFilePath(docId);
        if (filePath != null && !filePath.isEmpty()) {
            fileStorageService.delete(filePath);
        }

        // Delete from SQLite
        documentRepository.delete(docId);

        log.info("Document deleted: {}", docId);
        return ResponseEntity.ok(Map.of("status", "ok"));
    }

    /** 自动命名后把解析文本里携带的原文件名同步替换为新名称 */
    private static String renameContentReferences(String content, String originalName, String effectiveName) {
        if (content == null || originalName == null || effectiveName == null) {
            return content;
        }
        if (content.startsWith("# " + originalName)) {
            return "# " + effectiveName + content.substring(2 + originalName.length());
        }
        String imagePrefix = "图片文件：" + originalName;
        if (content.startsWith(imagePrefix)) {
            return "图片文件：" + effectiveName + content.substring(imagePrefix.length());
        }
        return content;
    }

    private float[] toFloatArray(double[] doubles) {
        float[] floats = new float[doubles.length];
        for (int i = 0; i < doubles.length; i++) {
            floats[i] = (float) doubles[i];
        }
        return floats;
    }
}
