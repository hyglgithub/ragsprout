package com.ragsprout.agent.eval;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.ragsprout.agent.integration.MilvusVectorClient;
import com.ragsprout.agent.config.SQLiteConfig;
import com.ragsprout.agent.api.controller.AsyncDocumentController;
import com.ragsprout.agent.api.controller.DocumentController;
import com.ragsprout.agent.common.exception.RagException;
import com.ragsprout.agent.domain.Chunk;
import com.ragsprout.agent.repository.DocumentRepository;
import com.ragsprout.agent.service.document.AsyncDocumentService;
import com.ragsprout.agent.service.document.FileStorageService;
import com.ragsprout.agent.service.document.OcrService;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.MethodOrderer;
import org.junit.jupiter.api.Order;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import org.junit.jupiter.api.TestMethodOrder;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.mock.web.MockMultipartFile;
import org.springframework.test.context.ActiveProfiles;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.time.LocalDateTime;
import java.util.*;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Failure handling & index consistency evaluation for D3/D4.
 * Writes eval/reports/reliability.{json,md}.
 */
@SpringBootTest(properties = {
        "milvus.collection-name=kb_eval_reliability",
        "spring.datasource.url=jdbc:sqlite:target/kb-reliability-eval.db?busy_timeout=5000&transaction_mode=IMMEDIATE",
        "file.storage.path=target/kb-reliability-eval-data/",
        "url-import.allow-private-hosts=true",
        "async-upload.workers=3",
        "async-upload.queue-capacity=20",
        "async-upload.timeout-minutes=1",
        "async-upload.watchdog-interval-seconds=1"
})
@ActiveProfiles("test")
@Import(EvalFailureConfig.class)
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
class ReliabilityEvalTest {

    @Autowired private AsyncDocumentController asyncDocumentController;
    @Autowired private AsyncDocumentService asyncDocumentService;
    @Autowired private DocumentController documentController;
    @Autowired private MilvusVectorClient milvusClient;
    @Autowired private DocumentRepository documentRepository;
    @Autowired private FileStorageService fileStorageService;
    @Autowired private OcrService ocrService;
    @Autowired private JdbcTemplate jdbcTemplate;

    private final JsonObject report = new JsonObject();
    private final List<String> checks = Collections.synchronizedList(new ArrayList<>());

    @BeforeAll
    void setUp() {
        EvalFailureConfig.FAIL_EMBEDDING.set(false);
        purgeAllDocuments();
    }

    @AfterAll
    void tearDown() {
        EvalFailureConfig.FAIL_EMBEDDING.set(false);
        purgeAllDocuments();
    }

    @BeforeEach
    void resetFlag() {
        EvalFailureConfig.FAIL_EMBEDDING.set(false);
    }

    private void purgeAllDocuments() {
        for (Map<String, Object> row : documentRepository.findAll()) {
            String docId = String.valueOf(row.get("doc_id"));
            try {
                milvusClient.deleteByDocId(docId);
            } catch (Exception ignored) {
                // best effort
            }
            Object filePath = row.get("file_path");
            if (filePath != null && !String.valueOf(filePath).isBlank()) {
                try {
                    fileStorageService.delete(String.valueOf(filePath));
                } catch (Exception ignored) {
                    // best effort
                }
            }
            try {
                documentRepository.delete(docId);
            } catch (Exception ignored) {
                // best effort
            }
        }
    }

    private Map<String, Object> uploadAsync(String fileName, String content) {
        MockMultipartFile file = new MockMultipartFile("file", fileName, "text/markdown",
                content.getBytes(StandardCharsets.UTF_8));
        return asyncDocumentController.uploadAsync(file, null, null).getBody();
    }

    private Map<String, Object> waitTerminal(String docId, long timeoutMs) throws InterruptedException {
        long deadline = System.currentTimeMillis() + timeoutMs;
        Map<String, Object> last = null;
        while (System.currentTimeMillis() < deadline) {
            last = asyncDocumentService.status(docId);
            if (!"processing".equals(last.get("status"))) {
                return last;
            }
            Thread.sleep(100);
        }
        fail("Timed out waiting for document " + docId + ", last=" + last);
        return last;
    }

    private int milvusChunkCount(String docId) {
        var results = milvusClient.queryByDocId(docId);
        return results == null ? 0 : results.size();
    }

    private void check(String name, boolean condition, String detail) {
        JsonObject item = new JsonObject();
        item.addProperty("name", name);
        item.addProperty("passed", condition);
        item.addProperty("detail", detail == null ? "" : detail);
        JsonArray arr = report.has("checks") ? report.getAsJsonArray("checks") : new JsonArray();
        arr.add(item);
        report.add("checks", arr);
        checks.add(name + ": " + (condition ? "PASS" : "FAIL") + (detail == null ? "" : " - " + detail));
        if (!condition) {
            fail(name + ": " + detail);
        }
    }

    @Test
    @Order(1)
    void d3ParseFailureReportedAndRetryIdempotent() throws Exception {
        int before = documentRepository.findAll().size();
        Map<String, Object> accepted = uploadAsync("broken-" + System.nanoTime() + ".pdf",
                "this is not a real pdf file content");
        String docId = String.valueOf(accepted.get("id"));
        Map<String, Object> status = waitTerminal(docId, 20_000);
        check("D3 parse failure -> failed status", "failed".equals(status.get("status")), "status=" + status);
        String error = String.valueOf(status.get("error"));
        check("D3 parse failure has clear reason", error.contains("解析") || error.contains("处理失败"), error);
        check("D3 failed document keeps original file", documentRepository.findById(docId) != null,
                "doc row exists");
        check("D3 failed document has no chunks", milvusChunkCount(docId) == 0, "milvus=0");

        asyncDocumentController.reindexAsync(docId);
        Map<String, Object> retried = waitTerminal(docId, 20_000);
        check("D3 retry of unparseable doc fails again", "failed".equals(retried.get("status")),
                String.valueOf(retried.get("error")));
        int after = documentRepository.findAll().size();
        check("D3 retry does not create duplicate document", after == before + 1,
                "before=" + before + ", after=" + after);
        check("D3 retry does not leave chunks", milvusChunkCount(docId) == 0, "milvus=0");
    }

    @Test
    @Order(2)
    void d3EmbeddingFailureRollsBackAndRecoveryIsIdempotent() throws Exception {
        EvalFailureConfig.FAIL_EMBEDDING.set(true);
        Map<String, Object> accepted = uploadAsync("embed-fail-" + System.nanoTime() + ".md",
                "# 向量故障测试\n\n" + "这是一段用于故障注入与恢复的测试内容。".repeat(20));
        String docId = String.valueOf(accepted.get("id"));
        Map<String, Object> failed = waitTerminal(docId, 20_000);
        check("D3 embedding failure -> failed status", "failed".equals(failed.get("status")), String.valueOf(failed));
        String error = String.valueOf(failed.get("error"));
        check("D3 embedding failure reason recorded", error.contains("向量") || error.contains("处理失败"), error);
        check("D3 embedding failure rolls back chunk_order",
                documentRepository.findChunkOrder(docId).isEmpty(), "chunk_order empty");
        check("D3 embedding failure leaves no milvus chunks", milvusChunkCount(docId) == 0, "milvus=0");
        check("D3 embedding failure keeps chunk_count 0",
                documentRepository.findById(docId).get("chunk_count") instanceof Number n && n.intValue() == 0,
                String.valueOf(documentRepository.findById(docId).get("chunk_count")));
        String filePath = documentRepository.findFilePath(docId);
        byte[] stored = fileStorageService.readBytes(filePath);
        check("D3 failed upload keeps stored file for retry", stored.length > 0, "bytes=" + stored.length);

        int docsBeforeRetry = documentRepository.findAll().size();
        EvalFailureConfig.FAIL_EMBEDDING.set(false);
        asyncDocumentController.reindexAsync(docId);
        Map<String, Object> recovered = waitTerminal(docId, 30_000);
        check("D3 retry after fix -> indexed", "indexed".equals(recovered.get("status")), String.valueOf(recovered));
        int chunks = ((Number) recovered.get("chunkCount")).intValue();
        check("D3 retry produces chunks", chunks > 0, "chunks=" + chunks);
        check("D3 retry no duplicate document", documentRepository.findAll().size() == docsBeforeRetry,
                "docs=" + documentRepository.findAll().size());
        check("D4 milvus chunks == chunk_count == chunk_order",
                milvusChunkCount(docId) == chunks && documentRepository.findChunkOrder(docId).size() == chunks,
                "milvus=" + milvusChunkCount(docId) + ", order=" + documentRepository.findChunkOrder(docId).size());
    }

    @Test
    @Order(3)
    void d3ReindexFailurePreservesOldChunks() throws Exception {
        Map<String, Object> accepted = uploadAsync("reindex-fail-" + System.nanoTime() + ".md",
                "# 重建索引回滚测试\n\n" + "旧索引内容必须保留，重建失败后仍可检索。".repeat(25));
        String docId = String.valueOf(accepted.get("id"));
        Map<String, Object> indexed = waitTerminal(docId, 30_000);
        assertEquals("indexed", indexed.get("status"));
        int oldChunks = ((Number) indexed.get("chunkCount")).intValue();
        List<Long> oldIds = documentRepository.findChunkOrder(docId);
        check("D4 initial upload consistent",
                oldChunks > 0 && oldIds.size() == oldChunks && milvusChunkCount(docId) == oldChunks,
                "chunks=" + oldChunks);

        EvalFailureConfig.FAIL_EMBEDDING.set(true);
        asyncDocumentController.reindexAsync(docId);
        Map<String, Object> failed = waitTerminal(docId, 20_000);
        check("D3 reindex failure reported", "failed".equals(failed.get("status")), String.valueOf(failed.get("error")));
        check("D4 reindex failure preserves old milvus chunks",
                milvusChunkCount(docId) == oldChunks && documentRepository.findChunkOrder(docId).equals(oldIds),
                "milvus=" + milvusChunkCount(docId) + ", order=" + documentRepository.findChunkOrder(docId));

        EvalFailureConfig.FAIL_EMBEDDING.set(false);
        asyncDocumentController.reindexAsync(docId);
        Map<String, Object> recovered = waitTerminal(docId, 30_000);
        check("D4 reindex after fix succeeds", "indexed".equals(recovered.get("status")), String.valueOf(recovered));
        int newChunks = ((Number) recovered.get("chunkCount")).intValue();
        check("D4 reindex chunks consistent",
                newChunks == oldChunks && milvusChunkCount(docId) == newChunks
                        && documentRepository.findChunkOrder(docId).size() == newChunks,
                "chunks=" + newChunks);
    }

    @Test
    @Order(4)
    void d3TimeoutWatchdogAndRestartRecovery() throws Exception {
        // 1) Timeout recovery
        String docId = setupManualProcessingDoc("timeout-" + System.nanoTime() + ".md",
                LocalDateTime.now().minusMinutes(3).toString(), "embedding", 40);
        long deadline = System.currentTimeMillis() + 8_000;
        Map<String, Object> status = null;
        while (System.currentTimeMillis() < deadline) {
            status = asyncDocumentService.status(docId);
            if ("failed".equals(status.get("status"))) {
                break;
            }
            Thread.sleep(200);
        }
        check("D3 stale processing task auto-recycled", status != null && "failed".equals(status.get("status")),
                String.valueOf(status));
        check("D3 timeout stage/error recorded",
                "timeout".equals(status.get("stage")) && String.valueOf(status.get("error")).contains("超时"),
                "stage=" + status.get("stage") + ", error=" + status.get("error"));
        check("D3 timeout keeps last progress", status.get("progress") instanceof Number n && n.intValue() == 40,
                String.valueOf(status.get("progress")));
        asyncDocumentController.reindexAsync(docId);
        Map<String, Object> recovered = waitTerminal(docId, 30_000);
        check("D3 timed-out task can be retried", "indexed".equals(recovered.get("status")), String.valueOf(recovered));
        documentRepository.delete(docId);
        String filePath = documentRepository.findFilePath(docId);

        // 2) Restart recovery helper
        String staleId = setupManualProcessingDoc("restart-" + System.nanoTime() + ".md",
                LocalDateTime.now().toString(), "parsing", 15);
        int interrupted = SQLiteConfig.recoverInterruptedProcessing(jdbcTemplate);
        Map<String, Object> doc = documentRepository.findById(staleId);
        check("D4 restart marks interrupted processing failed",
                interrupted >= 1 && "failed".equals(doc.get("process_status"))
                        && "interrupted".equals(doc.get("process_stage"))
                        && String.valueOf(doc.get("process_error")).contains("重启"),
                "status=" + doc.get("process_status") + ", stage=" + doc.get("process_stage"));
        asyncDocumentController.reindexAsync(staleId);
        Map<String, Object> restartRecovered = waitTerminal(staleId, 30_000);
        check("D4 interrupted task can recover via reindex",
                "indexed".equals(restartRecovered.get("status")), String.valueOf(restartRecovered));
        if (filePath != null) {
            fileStorageService.delete(filePath);
        }
    }

    private String setupManualProcessingDoc(String fileName, String startedAt, String stage, int progress) {
        String docId = UUID.randomUUID().toString();
        byte[] bytes = ("# 手动占位文档\n\n" + "手动注入用于验证超时与重启恢复。".repeat(15)
                + "\n\nMARK-" + docId).getBytes(StandardCharsets.UTF_8);
        String filePath = fileStorageService.store(docId, fileName, bytes);
        String hash = sha256(bytes);
        documentRepository.save(docId, fileName, "用户上传", 0, hash, filePath, null, 0);
        documentRepository.updateFileSize(docId, bytes.length);
        documentRepository.setProcessState(docId, "processing", stage, progress, null);
        documentRepository.markProcessStarted(docId, startedAt);
        return docId;
    }

    private static String sha256(byte[] bytes) {
        try {
            java.security.MessageDigest md = java.security.MessageDigest.getInstance("SHA-256");
            byte[] hash = md.digest(bytes);
            StringBuilder sb = new StringBuilder();
            for (byte b : hash) {
                sb.append(String.format("%02x", b));
            }
            return sb.toString();
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    @Test
    @Order(5)
    void d3OcrPartialPageFailureDegradesGracefully() throws Exception {
        Path valid = EvalSupport.localRoot().resolve("corpus/synthetic/image/invoice-01.png");
        assumeTrue(Files.exists(valid));
        byte[] good = Files.readAllBytes(valid);
        byte[] bad = new byte[]{1, 2, 3, 4, 5, 6};
        List<OcrService.OcrResult> results = ocrService.recognizeBatch(List.of(bad, good), 0);
        check("D3 OCR batch returns result per page", results.size() == 2, "size=" + results.size());
        check("D3 OCR bad page degrades to empty without throwing",
                results.get(0) != null && (results.get(0).text() == null || results.get(0).text().isEmpty()),
                String.valueOf(results.get(0)));
        check("D3 OCR good page preserved",
                results.get(1) != null && results.get(1).text() != null && !results.get(1).text().isBlank(),
                results.get(1) == null ? "null" : "chars=" + results.get(1).text().length());
    }

    @Test
    @Order(6)
    void d4ChunkLifecycleAndOrderConsistency() throws Exception {
        Map<String, Object> accepted = uploadAsync("chunk-order-" + System.nanoTime() + ".md",
                "# 切片顺序测试\n\n" + "切片顺序必须保持一致，编辑后不改变位置。".repeat(30));
        String docId = String.valueOf(accepted.get("id"));
        Map<String, Object> indexed = waitTerminal(docId, 30_000);
        assertEquals("indexed", indexed.get("status"));
        int initialCount = ((Number) indexed.get("chunkCount")).intValue();
        check("D4 upload chunks consistent",
                initialCount > 0 && milvusChunkCount(docId) == initialCount
                        && documentRepository.findChunkOrder(docId).size() == initialCount,
                "chunks=" + initialCount);

        List<Map<String, Object>> chunks = getChunks(docId);
        check("D4 chunk list order size matches", chunks.size() == initialCount, "size=" + chunks.size());
        String firstId = String.valueOf(chunks.get(1).get("milvusId"));
        String newText = "编辑后的切片内容 EDIT-CHUNK-" + System.nanoTime();
        ResponseEntity<Map<String, String>> editResp = documentController.updateChunk(firstId, Map.of("text", newText));
        assertEquals(200, editResp.getStatusCode().value());
        String newId = editResp.getBody().get("milvusId");
        List<Map<String, Object>> afterEdit = getChunks(docId);
        check("D4 edit keeps chunk count and position",
                afterEdit.size() == initialCount
                        && newId.equals(String.valueOf(afterEdit.get(1).get("milvusId")))
                        && String.valueOf(afterEdit.get(1).get("chunkText")).contains("EDIT-CHUNK-"),
                "index1 id=" + afterEdit.get(1).get("milvusId") + ", expected=" + newId);
        check("D4 chunk_order updated to new primary key",
                documentRepository.findChunkOrder(docId).contains(Long.parseLong(newId))
                        && !documentRepository.findChunkOrder(docId).contains(Long.parseLong(firstId)),
                "order=" + documentRepository.findChunkOrder(docId));
        check("D4 edited chunk count unchanged",
                ((Number) documentRepository.findById(docId).get("chunk_count")).intValue() == initialCount,
                "chunk_count=" + documentRepository.findById(docId).get("chunk_count"));

        ResponseEntity<Map<String, Object>> addResp = documentController.addChunk(docId, Map.of("text", "新增切片 ADD-CHUNK"));
        assertEquals(200, addResp.getStatusCode().value());
        List<Map<String, Object>> afterAdd = getChunks(docId);
        check("D4 add chunk appends at end",
                afterAdd.size() == initialCount + 1
                        && String.valueOf(afterAdd.get(afterAdd.size() - 1).get("chunkText")).contains("ADD-CHUNK"),
                "size=" + afterAdd.size());

        String addId = String.valueOf(afterAdd.get(afterAdd.size() - 1).get("milvusId"));
        documentController.deleteChunk(addId, docId);
        List<Map<String, Object>> afterDelete = getChunks(docId);
        check("D4 delete chunk removes and decrements",
                afterDelete.size() == initialCount
                        && ((Number) documentRepository.findById(docId).get("chunk_count")).intValue() == initialCount
                        && documentRepository.findChunkOrder(docId).size() == initialCount,
                "size=" + afterDelete.size());

        String filePath = documentRepository.findFilePath(docId);
        documentController.deleteDocument(docId);
        check("D4 delete document removes all stores",
                documentRepository.findById(docId) == null && milvusChunkCount(docId) == 0
                        && documentRepository.findChunkOrder(docId).isEmpty()
                        && !Files.exists(Paths.get("target/kb-reliability-eval-data").resolve(filePath)),
                "sqlite/milvus/order/file cleaned");
    }

    @Test
    @Order(7)
    void d4ConcurrentUploadAndDeleteLeavesNoOrphans() throws Exception {
        String tag = String.valueOf(System.nanoTime());
        Map<String, Object> d1 = uploadAsync("concurrent-del-1-" + tag + ".md", "# 并发删除 1\n\n" + "内容甲".repeat(60));
        Map<String, Object> d2 = uploadAsync("concurrent-del-2-" + tag + ".md", "# 并发删除 2\n\n" + "内容乙".repeat(60));
        Map<String, Object> d3 = uploadAsync("concurrent-del-3-" + tag + ".md", "# 并发删除 3\n\n" + "内容丙".repeat(60));
        String id1 = String.valueOf(d1.get("id"));
        String id2 = String.valueOf(d2.get("id"));
        String id3 = String.valueOf(d3.get("id"));
        documentController.deleteDocument(id1);
        Map<String, Object> s2 = waitTerminal(id2, 30_000);
        Map<String, Object> s3 = waitTerminal(id3, 30_000);
        Thread.sleep(800);
        check("D4 concurrent remaining uploads completed",
                "indexed".equals(s2.get("status")) && "indexed".equals(s3.get("status")),
                "s2=" + s2.get("status") + ", s3=" + s3.get("status"));
        check("D4 deleted-in-flight upload leaves no row/chunks",
                documentRepository.findById(id1) == null && milvusChunkCount(id1) == 0
                        && documentRepository.findChunkOrder(id1).isEmpty(),
                "milvus=" + milvusChunkCount(id1));
        check("D4 remaining chunks match chunk_count",
                milvusChunkCount(id2) == ((Number) s2.get("chunkCount")).intValue()
                        && milvusChunkCount(id3) == ((Number) s3.get("chunkCount")).intValue(),
                "ok");
    }

    @SuppressWarnings("unchecked")
    private List<Map<String, Object>> getChunks(String docId) {
        Map<String, Object> body = documentController.getChunks(docId).getBody();
        assertNotNull(body);
        return (List<Map<String, Object>>) body.get("chunks");
    }

    private static void assumeTrue(boolean condition) {
        org.junit.jupiter.api.Assumptions.assumeTrue(condition);
    }

    @AfterAll
    void writeReport() {
        report.addProperty("suite", "reliability");
        report.addProperty("generatedAt", EvalSupport.nowIso());
        report.add("summary", EvalSupport.toJsonArray(checks));
        StringBuilder md = new StringBuilder("# Reliability & consistency evaluation (D3/D4)\n\n");
        md.append("Generated: ").append(EvalSupport.nowIso()).append("\n\n");
        md.append("| check | result | detail |\n|---|---|---|\n");
        if (report.has("checks")) {
            for (var el : report.getAsJsonArray("checks")) {
                JsonObject c = el.getAsJsonObject();
                md.append("| ").append(EvalSupport.escapeMd(EvalSupport.str(c, "name", "")))
                        .append(" | ").append(c.get("passed").getAsBoolean() ? "PASS" : "FAIL")
                        .append(" | ").append(EvalSupport.escapeMd(EvalSupport.str(c, "detail", "")))
                        .append(" |\n");
            }
        }
        EvalSupport.writeReport("reliability", report, md.toString());
    }
}
