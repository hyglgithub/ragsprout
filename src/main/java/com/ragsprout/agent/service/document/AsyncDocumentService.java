package com.ragsprout.agent.service.document;

import com.ragsprout.agent.integration.MilvusVectorClient;
import com.ragsprout.agent.config.AsyncUploadProperties;
import com.ragsprout.agent.config.RagProperties;
import com.ragsprout.agent.common.exception.RagException;
import com.ragsprout.agent.domain.Chunk;
import com.ragsprout.agent.domain.ParseResult;
import com.ragsprout.agent.repository.DocumentRepository;
import com.ragsprout.agent.service.embedding.EmbeddingService;
import com.ragsprout.agent.service.knowledge.KnowledgeService;
import com.ragsprout.agent.common.util.TextUtil;
import io.milvus.v2.service.vector.response.QueryResp;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import jakarta.annotation.PreDestroy;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import org.springframework.web.multipart.MultipartFile;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.LocalDateTime;
import java.time.format.DateTimeParseException;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * 异步文档处理：上传/重建索引立即返回占位文档，后台完成解析、切片、向量化与写入 Milvus。
 * 线程与队列有界；任务状态持久化在 SQLite documents 表，服务重启后中断任务标记为失败可重试。
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class AsyncDocumentService {

    private static final int MAX_NAME_BYTES = 250;
    private static final int EMBED_PROGRESS_BATCH = 32;
    private static final int MAX_ERROR_LENGTH = 300;

    private final DocumentService documentService;
    private final ChunkService chunkService;
    private final EmbeddingService embeddingService;
    private final MilvusVectorClient milvusClient;
    private final DocumentRepository documentRepository;
    private final RagProperties ragConfig;
    private final FileStorageService fileStorageService;
    private final KnowledgeService knowledgeService;
    private final AsyncUploadProperties asyncUploadConfig;
    private final MeterRegistry meterRegistry;

    private ThreadPoolExecutor executor;
    private ScheduledExecutorService watchdog;
    private final Map<String, Future<?>> runningTasks = new ConcurrentHashMap<>();
    private final Map<String, Long> taskStartMs = new ConcurrentHashMap<>();
    private Counter successCounter;
    private Counter failedCounter;
    private Counter timeoutCounter;
    private Counter rejectedCounter;

    private synchronized void ensureExecutor() {
        if (executor != null) {
            return;
        }
        int workers = Math.max(1, asyncUploadConfig.getWorkers());
        int queueCapacity = Math.max(1, asyncUploadConfig.getQueueCapacity());
        AtomicInteger seq = new AtomicInteger();
        executor = new ThreadPoolExecutor(workers, workers, 60L, TimeUnit.SECONDS,
                new LinkedBlockingQueue<>(queueCapacity), r -> {
                    Thread t = new Thread(r, "doc-async-" + seq.incrementAndGet());
                    t.setDaemon(true);
                    return t;
                }, new ThreadPoolExecutor.AbortPolicy());
        watchdog = Executors.newSingleThreadScheduledExecutor(r -> {
            Thread t = new Thread(r, "doc-async-watchdog");
            t.setDaemon(true);
            return t;
        });
        long period = Math.max(1, asyncUploadConfig.getWatchdogIntervalSeconds());
        watchdog.scheduleAtFixedRate(this::reapTimedOutTasks, period, period, TimeUnit.SECONDS);
        registerMetrics();
    }

    private void registerMetrics() {
        Gauge.builder("kb.async.queue.depth", executor, e -> e.getQueue().size()).register(meterRegistry);
        Gauge.builder("kb.async.active.workers", executor, ThreadPoolExecutor::getActiveCount).register(meterRegistry);
        Gauge.builder("kb.async.workers", executor, ThreadPoolExecutor::getMaximumPoolSize).register(meterRegistry);
        successCounter = Counter.builder("kb.async.tasks").tag("result", "success").register(meterRegistry);
        failedCounter = Counter.builder("kb.async.tasks").tag("result", "failed").register(meterRegistry);
        timeoutCounter = Counter.builder("kb.async.tasks").tag("result", "timeout").register(meterRegistry);
        rejectedCounter = Counter.builder("kb.async.tasks").tag("result", "rejected").register(meterRegistry);
    }

    @PreDestroy
    public void shutdown() {
        if (watchdog != null) {
            watchdog.shutdownNow();
        }
        if (executor != null) {
            executor.shutdownNow();
        }
    }

    // ------------------------------------------------------------------
    // Public entry points
    // ------------------------------------------------------------------

    public Map<String, Object> submitUpload(MultipartFile file, String source, String folderId) {
        if (!asyncUploadConfig.isEnabled()) {
            throw new RagException("ASYNC_DISABLED", "异步处理未启用");
        }
        if (file == null || file.isEmpty()) {
            throw new RagException("EMPTY_FILE", "上传文件为空");
        }
        String targetFolderId = folderId == null || folderId.isBlank() ? null : folderId;
        if (targetFolderId != null) {
            knowledgeService.requireFolder(targetFolderId);
        }
        String fileName = file.getOriginalFilename();
        if (fileName == null || fileName.isBlank()) {
            fileName = "file";
        }
        if (fileName.length() > 255 || fileName.getBytes(StandardCharsets.UTF_8).length > MAX_NAME_BYTES) {
            throw new RagException("INVALID_NAME", "文件名过长（最多 255 个字符且不超过 250 字节）");
        }
        String effSource = source == null || source.isBlank() ? "用户上传" : source;
        final String uploadName = fileName;

        byte[] bytes;
        try {
            bytes = file.getBytes();
        } catch (IOException e) {
            throw new RagException("UPLOAD_FAILED", "读取上传文件失败", e);
        }
        String fileHash = sha256Hex(bytes);
        Map<String, Object> existing = documentRepository.findByHash(fileHash);
        if (existing != null) {
            return duplicateResult(existing);
        }

        ensureExecutor();
        String docId = UUID.randomUUID().toString();
        String filePath = fileStorageService.store(docId, fileName, bytes);
        int sortOrder = knowledgeService.nextTopSortOrder(targetFolderId);
        boolean rowSaved = false;
        try {
            documentRepository.save(docId, fileName, effSource, 0, fileHash, filePath, targetFolderId, sortOrder);
            rowSaved = true;
            documentRepository.updateFileSize(docId, bytes.length);
            enqueue(docId, uploadName, effSource, () -> processDocument(docId, uploadName, effSource, false));
        } catch (Exception e) {
            if (rowSaved) {
                safeDeleteDocument(docId);
                try {
                    documentRepository.deleteChunkOrder(docId);
                } catch (Exception ignored) {
                    // best effort
                }
            }
            try {
                fileStorageService.delete(filePath);
            } catch (Exception ignored) {
                // best effort
            }
            if (e instanceof RagException re) {
                throw re;
            }
            log.error("Failed to submit async upload: {}", fileName, e);
            throw new RagException("UPLOAD_FAILED", "提交后台处理任务失败：" + sanitizeError(e.getMessage()), e);
        }

        Map<String, Object> row = documentRepository.findById(docId);
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("id", docId);
        result.put("name", fileName);
        result.put("source", effSource);
        result.put("uploadTime", LocalDateTime.now().toString());
        result.put("chunkCount", 0);
        result.put("folderId", targetFolderId);
        result.put("sortOrder", sortOrder);
        result.put("indexed", false);
        result.put("status", "processing");
        result.put("stage", "queued");
        result.put("progress", 0);
        result.put("fileSize", (long) bytes.length);
        if (row != null && row.get("upload_time") != null) {
            result.put("uploadTime", row.get("upload_time"));
        }
        log.info("Async upload accepted: docId={}, name={}, size={}B, folderId={}", docId, fileName, bytes.length, targetFolderId);
        return result;
    }

    public Map<String, Object> submitReindex(String docId) {
        if (!asyncUploadConfig.isEnabled()) {
            throw new RagException("ASYNC_DISABLED", "异步处理未启用");
        }
        Map<String, Object> row = knowledgeService.requireDocument(docId);
        String status = row.get("process_status") != null ? String.valueOf(row.get("process_status")) : "";
        if ("processing".equals(status)) {
            throw new RagException("DOCUMENT_PROCESSING", "文档正在处理中，请稍候");
        }
        String filePath = documentRepository.findFilePath(docId);
        if (filePath == null || filePath.isBlank()) {
            throw new RagException("FILE_NOT_FOUND", "文档缺少原始文件，无法重新索引");
        }
        ensureExecutor();
        String fileName = row.get("name") != null ? String.valueOf(row.get("name")) : docId;
        String source = row.get("source") != null ? String.valueOf(row.get("source")) : "用户上传";
        enqueue(docId, fileName, source, () -> processDocument(docId, fileName, source, true));
        log.info("Async reindex accepted: docId={}, name={}", docId, fileName);
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("id", docId);
        result.put("name", fileName);
        result.put("source", source);
        result.put("indexed", false);
        result.put("status", "processing");
        result.put("stage", "queued");
        result.put("progress", 0);
        result.put("chunkCount", row.get("chunk_count") instanceof Number n ? n.intValue() : 0);
        return result;
    }

    public Map<String, Object> status(String docId) {
        Map<String, Object> row = knowledgeService.requireDocument(docId);
        Map<String, Object> doc = knowledgeService.toDocInfo(row);
        Object count = doc.get("chunkCount");
        doc.put("indexed", count instanceof Number n && n.intValue() > 0);
        if (row.get("process_started_at") != null) {
            doc.put("startedAt", row.get("process_started_at"));
        }
        if (row.get("process_finished_at") != null) {
            doc.put("finishedAt", row.get("process_finished_at"));
        }
        return doc;
    }

    // ------------------------------------------------------------------
    // Queue submission & watchdog
    // ------------------------------------------------------------------

    private void enqueue(String docId, String name, String source, Runnable task) {
        String now = LocalDateTime.now().toString();
        taskStartMs.put(docId, System.currentTimeMillis());
        documentRepository.setProcessState(docId, "processing", "queued", 0, null);
        documentRepository.markProcessStarted(docId, now);
        Future<?> future;
        try {
            future = executor.submit(() -> {
                long startMs = System.currentTimeMillis();
                try {
                    task.run();
                } catch (Exception e) {
                    log.error("[async-{}] task crashed: name={}, reason={}", docId, name, sanitizeError(e.getMessage()), e);
                    String error = "处理失败：" + sanitizeError(e.getMessage());
                    try {
                        documentRepository.setProcessState(docId, "failed", "failed", null, error);
                        documentRepository.markProcessFinished(docId, LocalDateTime.now().toString());
                    } catch (Exception ignored) {
                        // document may have been deleted
                    }
                    if (failedCounter != null) {
                        failedCounter.increment();
                    }
                } finally {
                    runningTasks.remove(docId);
                    taskStartMs.remove(docId);
                    log.info("[async-{}] task finished: name={}, elapsedMs={}",
                            docId, name, System.currentTimeMillis() - startMs);
                }
            });
        } catch (RejectedExecutionException e) {
            taskStartMs.remove(docId);
            documentRepository.setProcessState(docId, "failed", "rejected", null, "处理队列已满，请稍后重试");
            documentRepository.markProcessFinished(docId, LocalDateTime.now().toString());
            if (rejectedCounter != null) {
                rejectedCounter.increment();
            }
            throw new RagException("QUEUE_FULL", "后台处理队列已满，请稍后重试", e, true);
        }
        runningTasks.put(docId, future);
    }

    private void reapTimedOutTasks() {
        try {
            long timeoutMs = Math.max(1, asyncUploadConfig.getTimeoutMinutes()) * 60_000L;
            List<Map<String, Object>> rows = documentRepository.listProcessingDocuments();
            long now = System.currentTimeMillis();
            for (Map<String, Object> row : rows) {
                String docId = String.valueOf(row.get("doc_id"));
                Object startedAt = row.get("process_started_at");
                if (startedAt == null) {
                    continue;
                }
                long started;
                try {
                    started = LocalDateTime.parse(String.valueOf(startedAt)).atZone(java.time.ZoneId.systemDefault()).toInstant().toEpochMilli();
                } catch (DateTimeParseException e) {
                    continue;
                }
                if (now - started <= timeoutMs) {
                    continue;
                }
                Future<?> future = runningTasks.remove(docId);
                if (future != null) {
                    future.cancel(true);
                }
                int progress = row.get("process_progress") instanceof Number n ? n.intValue() : 0;
                String error = "处理超时（超过 " + asyncUploadConfig.getTimeoutMinutes() + " 分钟），已自动终止，请重试";
                documentRepository.setProcessState(docId, "failed", "timeout", progress, error);
                documentRepository.markProcessFinished(docId, LocalDateTime.now().toString());
                if (timeoutCounter != null) {
                    timeoutCounter.increment();
                }
                taskStartMs.remove(docId);
                log.warn("[async-{}] task timed out: startedAt={}, timeoutMinutes={}",
                        docId, startedAt, asyncUploadConfig.getTimeoutMinutes());
            }
        } catch (Exception e) {
            log.warn("Async document watchdog error: {}", e.getMessage());
        }
    }

    // ------------------------------------------------------------------
    // Background pipeline
    // ------------------------------------------------------------------

    private void processDocument(String docId, String fileName, String source, boolean reindex) {
        long startMs = System.currentTimeMillis();
        boolean replacedOldMilvus = false;
        boolean insertedNew = false;
        List<QueryResp.QueryResult> oldChunks = null;
        try {
            String filePath = documentRepository.findFilePath(docId);
            if (filePath == null || filePath.isBlank()) {
                fail(docId, "文档缺少原始文件，无法重新索引");
                return;
            }
            byte[] bytes;
            try {
                bytes = fileStorageService.readBytes(filePath);
            } catch (Exception e) {
                fail(docId, "原文档文件不存在或无法读取，无法重新索引");
                return;
            }
            updateProgress(docId, "parsing", 5);
            if (!isProcessing(docId)) {
                return;
            }
            ParseResult parseResult = documentService.parseDocument(fileName, bytes);
            if (!parseResult.isSuccess()) {
                fail(docId, "文档解析失败：" + safeText(parseResult.getErrorMessage(), "未知错误"));
                return;
            }
            String content = parseResult.getContent() == null ? "" : parseResult.getContent();
            String suggestedTitle = parseResult.getMetadata() != null
                    ? parseResult.getMetadata().get("suggestedTitle") : null;
            if (suggestedTitle == null && parseResult.getMimeType() != null
                    && TextUtil.isMarkdown(parseResult.getMimeType())) {
                suggestedTitle = DocumentTitleService.extractHeading(content);
            }
            String effectiveName = fileName;
            boolean autoRenamed = false;
            String resolvedName = DocumentTitleService.resolveName(fileName, suggestedTitle);
            if (resolvedName != null && !resolvedName.equals(fileName)) {
                effectiveName = resolvedName;
                autoRenamed = true;
                content = DocumentTitleService.renameContentReferences(content, fileName, effectiveName);
            }

            updateProgress(docId, "chunking", 20);
            List<Chunk> chunks = chunkService.chunkText(
                    content, ragConfig.getChunkSize(), ragConfig.getChunkOverlap(), source, parseResult.getMimeType());
            if (chunks.isEmpty()) {
                fail(docId, "未从文档中提取到有效文本");
                return;
            }

            int total = chunks.size();
            updateProgress(docId, "embedding", 30);
            if (!isProcessing(docId)) {
                log.warn("Async task superseded/aborted before embedding: docId={}", docId);
                return;
            }
            List<String> texts = new ArrayList<>(total);
            for (Chunk chunk : chunks) {
                texts.add(chunk.getContent());
            }
            // EmbeddingServiceImpl 内部按批有界并行，整体调用一次即可
            List<double[]> embeddings = embeddingService.embedBatch(texts);
            updateProgress(docId, "embedding", 85);
            if (!isProcessing(docId)) {
                log.warn("Async task superseded/aborted before indexing: docId={}", docId);
                return;
            }

            String storedName = TextUtil.truncateUtf8(effectiveName, MAX_NAME_BYTES);
            String sourceUrl = "/knowledge/" + docId + "/chunks";
            List<Map<String, Object>> rows = new ArrayList<>(total);
            for (int i = 0; i < total; i++) {
                Chunk chunk = chunks.get(i);
                Map<String, Object> row = new HashMap<>();
                row.put("chunk_text", chunk.getContent());
                row.put("text_dense", embeddings.get(i));
                row.put("doc_id", docId);
                row.put("source", storedName);
                row.put("source_url", sourceUrl);
                rows.add(row);
            }

            updateProgress(docId, "indexing", 88);
            if (reindex) {
                oldChunks = milvusClient.queryByDocId(docId);
                milvusClient.deleteByDocId(docId);
                replacedOldMilvus = true;
            }
            boolean reindexHadOld = reindex && oldChunks != null && !oldChunks.isEmpty();
            milvusClient.insert(rows);
            insertedNew = true;

            documentRepository.updateChunkCount(docId, total);
            if (autoRenamed) {
                documentRepository.updateName(docId, effectiveName);
            }
            documentRepository.saveChunkOrder(docId, sortedChunkIds(docId));
            // 可能被超时回收、删除或重新提交：条件更新保证原子提交
            if (documentRepository.markIndexedIfProcessing(docId) == 0) {
                log.warn("Async document no longer processing after Milvus insert, rolling back: docId={}", docId);
                milvusClient.deleteByDocId(docId);
                insertedNew = false;
                if (reindexHadOld) {
                    restoreOldChunks(docId, oldChunks);
                    replacedOldMilvus = false;
                } else {
                    documentRepository.deleteChunkOrder(docId);
                }
                return;
            }
            documentRepository.markProcessFinished(docId, LocalDateTime.now().toString());
            if (successCounter != null) {
                successCounter.increment();
            }
            log.info("[async-{}] completed: name={}, chunks={}, reindex={}, autoRenamed={}, elapsedMs={}",
                    docId, effectiveName, total, reindex, autoRenamed, System.currentTimeMillis() - startMs);
        } catch (Exception e) {
            log.error("Async document processing failed: docId={}, name={}, reindex={}", docId, fileName, reindex, e);
            if (insertedNew) {
                try {
                    milvusClient.deleteByDocId(docId);
                } catch (Exception cleanupError) {
                    log.warn("Failed to roll back Milvus chunks for {}: {}", docId, cleanupError.getMessage());
                }
            }
            if (reindex) {
                if (replacedOldMilvus) {
                    try {
                        restoreOldChunks(docId, oldChunks);
                    } catch (Exception cleanupError) {
                        log.warn("Failed to restore old chunks for {}: {}", docId, cleanupError.getMessage());
                    }
                }
            } else {
                try {
                    documentRepository.deleteChunkOrder(docId);
                } catch (Exception ignored) {
                    // best effort
                }
            }
            String status = documentRepository.findProcessStatus(docId);
            if ("processing".equals(status)) {
                fail(docId, "处理失败：" + sanitizeError(e.getMessage()));
            }
        }
    }

    private void fail(String docId, String message) {
        documentRepository.setProcessState(docId, "failed", "failed", null, safeText(message, "处理失败"));
        documentRepository.markProcessFinished(docId, LocalDateTime.now().toString());
        if (failedCounter != null) {
            failedCounter.increment();
        }
        log.info("[async-{}] failed: reason={}", docId, message);
    }

    private void updateProgress(String docId, String stage, int progress) {
        documentRepository.updateProcessProgress(docId, stage, progress);
        Long start = taskStartMs.get(docId);
        log.info("[async-{}] stage={} progress={}% elapsedMs={}", docId, stage, progress,
                start == null ? 0 : System.currentTimeMillis() - start);
    }

    private boolean isProcessing(String docId) {
        return "processing".equals(documentRepository.findProcessStatus(docId));
    }

    private void restoreOldChunks(String docId, List<QueryResp.QueryResult> oldChunks) {
        if (oldChunks == null || oldChunks.isEmpty()) {
            return;
        }
        try {
            List<String> texts = new ArrayList<>();
            List<Map<String, Object>> metas = new ArrayList<>();
            for (QueryResp.QueryResult old : oldChunks) {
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
                row.put("source", entity.get("source") != null ? String.valueOf(entity.get("source")) : docId);
                row.put("source_url", entity.get("source_url") != null
                        ? String.valueOf(entity.get("source_url")) : "/knowledge/" + docId + "/chunks");
                restoreRows.add(row);
            }
            milvusClient.insert(restoreRows);
            documentRepository.saveChunkOrder(docId, sortedChunkIds(docId));
            log.warn("Restored {} previous chunks for {} after failed async re-index", restoreRows.size(), docId);
        } catch (Exception e) {
            log.error("Failed to restore previous chunks for {}: {}", docId, e.getMessage());
        }
    }

    private List<Long> sortedChunkIds(String docId) {
        List<Long> ids = new ArrayList<>();
        List<QueryResp.QueryResult> results = milvusClient.queryByDocId(docId);
        if (results == null) {
            return ids;
        }
        for (QueryResp.QueryResult result : results) {
            Object rawId = result.getEntity() != null ? result.getEntity().get("id") : null;
            if (rawId == null) {
                continue;
            }
            try {
                ids.add(Long.parseLong(String.valueOf(rawId)));
            } catch (NumberFormatException ignored) {
                // ignore malformed id
            }
        }
        ids.sort(Long::compareTo);
        return ids;
    }

    private Map<String, Object> duplicateResult(Map<String, Object> existing) {
        Map<String, Object> duplicate = new LinkedHashMap<>();
        int existingChunks = existing.get("chunk_count") instanceof Number n ? n.intValue() : 0;
        duplicate.put("id", existing.get("doc_id"));
        duplicate.put("name", existing.get("name"));
        duplicate.put("source", existing.get("source"));
        duplicate.put("uploadTime", existing.get("upload_time"));
        duplicate.put("chunkCount", existingChunks);
        duplicate.put("folderId", existing.get("folder_id"));
        duplicate.put("sortOrder", existing.get("sort_order") instanceof Number n ? n.intValue() : 0);
        Object status = existing.get("process_status");
        duplicate.put("status", status != null ? String.valueOf(status) : (existingChunks > 0 ? "indexed" : "unindexed"));
        duplicate.put("indexed", existingChunks > 0);
        duplicate.put("duplicate", true);
        duplicate.put("warning", "文件已存在，已定位到原文档");
        if (existing.get("file_size") instanceof Number n) {
            duplicate.put("fileSize", n.longValue());
        }
        if (existing.get("process_stage") != null) {
            duplicate.put("stage", existing.get("process_stage"));
        }
        if (existing.get("process_progress") instanceof Number n) {
            duplicate.put("progress", n.intValue());
        }
        if (existing.get("process_error") != null) {
            duplicate.put("error", existing.get("process_error"));
        }
        return duplicate;
    }

    private void safeDeleteDocument(String docId) {
        try {
            documentRepository.delete(docId);
        } catch (Exception e) {
            log.warn("Failed to roll back document row {}: {}", docId, e.getMessage());
        }
    }

    private static String sha256Hex(byte[] bytes) {
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            byte[] hash = md.digest(bytes);
            StringBuilder sb = new StringBuilder(hash.length * 2);
            for (byte b : hash) {
                sb.append(String.format("%02x", b));
            }
            return sb.toString();
        } catch (Exception e) {
            throw new RagException("HASH_ERROR", "计算文件校验值失败", e);
        }
    }

    private static String sanitizeError(String message) {
        if (message == null || message.isBlank()) {
            return "未知错误";
        }
        String cleaned = message.replaceAll("[\\r\\n]+", " ").trim();
        return cleaned.length() > MAX_ERROR_LENGTH ? cleaned.substring(0, MAX_ERROR_LENGTH) + "..." : cleaned;
    }

    private static String safeText(String text, String fallback) {
        if (text == null || text.isBlank()) {
            return fallback;
        }
        return sanitizeError(text);
    }
}
