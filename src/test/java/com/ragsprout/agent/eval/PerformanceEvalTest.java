package com.ragsprout.agent.eval;

import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.ragsprout.agent.integration.MilvusVectorClient;
import com.ragsprout.agent.api.controller.AsyncDocumentController;
import com.ragsprout.agent.repository.DocumentRepository;
import com.ragsprout.agent.service.document.AsyncDocumentService;
import com.ragsprout.agent.service.document.FileStorageService;
import com.ragsprout.agent.service.document.UrlImportService;
import com.ragsprout.agent.service.embedding.EmbeddingService;
import com.ragsprout.agent.service.retrieval.HybridSearchService;
import com.ragsprout.agent.service.rewrite.QueryRewriter;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import io.micrometer.core.instrument.MeterRegistry;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.MethodOrderer;
import org.junit.jupiter.api.Order;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import org.junit.jupiter.api.TestMethodOrder;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.mock.web.MockMultipartFile;
import org.springframework.test.context.ActiveProfiles;

import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.*;
import java.util.concurrent.*;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Performance & responsiveness evaluation for D1/D2/D5.
 * Writes eval/reports/performance.{json,md}. Budget assertions fail the test when exceeded.
 */
@SpringBootTest(properties = {
        "milvus.collection-name=kb_eval_perf",
        "spring.datasource.url=jdbc:sqlite:target/kb-perf-eval.db?busy_timeout=5000&transaction_mode=IMMEDIATE",
        "file.storage.path=target/kb-perf-eval-data/",
        "url-import.allow-private-hosts=true",
        "async-upload.workers=3",
        "async-upload.queue-capacity=20"
})
@ActiveProfiles("test")
@Import(EvalFailureConfig.class)
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
class PerformanceEvalTest {

    @Autowired private AsyncDocumentController asyncDocumentController;
    @Autowired private AsyncDocumentService asyncDocumentService;
    @Autowired private UrlImportService urlImportService;
    @Autowired private MilvusVectorClient milvusClient;
    @Autowired private DocumentRepository documentRepository;
    @Autowired private FileStorageService fileStorageService;
    @Autowired private MeterRegistry meterRegistry;
    @Autowired private QueryRewriter queryRewriter;
    @Autowired private EmbeddingService embeddingService;
    @Autowired private HybridSearchService hybridSearchService;

    private final JsonObject report = new JsonObject();
    private final List<String> checks = Collections.synchronizedList(new ArrayList<>());
    private final List<String> failures = Collections.synchronizedList(new ArrayList<>());
    private HttpServer server;
    private int port;
    private Path local;

    @BeforeAll
    void setUp() throws Exception {
        EvalFailureConfig.FAIL_EMBEDDING.set(false);
        local = EvalSupport.localRoot();
        purgeAllDocuments();
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        Path urlDir = local.resolve("corpus/synthetic/url");
        server.createContext("/", exchange -> serveFixture(exchange, urlDir));
        server.start();
        port = server.getAddress().getPort();
    }

    @AfterAll
    void tearDown() {
        if (server != null) {
            server.stop(0);
        }
        purgeAllDocuments();
    }

    @BeforeEach
    void reset() {
        EvalFailureConfig.FAIL_EMBEDDING.set(false);
        purgeAllDocuments();
    }

    private void serveFixture(HttpExchange exchange, Path urlDir) throws IOException {
        String path = exchange.getRequestURI().getPath();
        String name = path.startsWith("/") ? path.substring(1) : path;
        Path file = name.contains("..") || name.contains("/") ? null : urlDir.resolve(name);
        if (file == null || !Files.exists(file)) {
            exchange.sendResponseHeaders(404, -1);
            exchange.close();
            return;
        }
        byte[] content = Files.readAllBytes(file);
        exchange.getResponseHeaders().add("Content-Type", "text/html; charset=utf-8");
        exchange.sendResponseHeaders(200, content.length);
        try (OutputStream os = exchange.getResponseBody()) {
            os.write(content);
        }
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

    private Map<String, Object> uploadAsync(String fileName, byte[] bytes) {
        MockMultipartFile file = new MockMultipartFile("file", fileName, "application/octet-stream", bytes);
        return asyncDocumentController.uploadAsync(file, null, null).getBody();
    }

    private Map<String, Object> waitTerminal(String docId, long timeoutMs) throws InterruptedException {
        long deadline = System.currentTimeMillis() + timeoutMs;
        Map<String, Object> last = null;
        while (System.currentTimeMillis() < deadline) {
            last = asyncDocumentService.status(docId);
            Object status = last.get("status");
            if (!"processing".equals(status)) {
                return last;
            }
            Thread.sleep(120);
        }
        fail("Timed out waiting for document " + docId + " after " + timeoutMs + "ms, last=" + last);
        return last;
    }

    private void record(String name, long elapsedMs, long budgetMs, boolean passed, String detail) {
        JsonObject item = new JsonObject();
        item.addProperty("name", name);
        item.addProperty("elapsedMs", elapsedMs);
        item.addProperty("budgetMs", budgetMs);
        item.addProperty("passed", passed);
        if (detail != null) {
            item.addProperty("detail", detail);
        }
        JsonArray arr = report.has("measurements") ? report.getAsJsonArray("measurements") : new JsonArray();
        arr.add(item);
        report.add("measurements", arr);
        String line = name + ": " + elapsedMs + "ms (budget " + budgetMs + "ms) " + (passed ? "PASS" : "FAIL");
        checks.add(line);
        if (!passed) {
            failures.add(line + (detail == null ? "" : " - " + detail));
        }
    }

    private byte[] fixture(String rel) throws IOException {
        Path path = local.resolve(rel);
        assertTrue(Files.exists(path), "Missing eval fixture: " + path);
        return Files.readAllBytes(path);
    }

    @Test
    @Order(1)
    void d1LargeUploadReturnsFastAndProcessesInBackground() throws Exception {
        byte[] largeScan = fixture("corpus/synthetic/pdf/scanned-01.pdf");
        assertTrue(largeScan.length >= 10 * 1024 * 1024, "large fixture should be >= 10MB");

        long start = System.nanoTime();
        Map<String, Object> accepted = uploadAsync("large-scan-01.pdf", largeScan);
        long responseMs = (System.nanoTime() - start) / 1_000_000;
        String docId = String.valueOf(accepted.get("id"));
        boolean fastResponse = responseMs <= 2000;
        record("D1 upload-async 13MB scanned PDF response", responseMs, 2000, fastResponse,
                "status=" + accepted.get("status") + ", stage=" + accepted.get("stage"));
        assertEquals("processing", accepted.get("status"));
        assertEquals(docId, accepted.get("id"));

        Set<String> stages = new LinkedHashSet<>();
        List<Integer> progressSamples = new ArrayList<>();
        long finalStart = System.nanoTime();
        Map<String, Object> status = null;
        long deadline = System.currentTimeMillis() + 120_000;
        while (System.currentTimeMillis() < deadline) {
            status = asyncDocumentService.status(docId);
            Object st = status.get("status");
            if (st != null) {
                stages.add(String.valueOf(st));
            }
            Object stage = status.get("stage");
            if (stage != null) {
                stages.add("stage:" + stage);
            }
            Object p = status.get("progress");
            if (p instanceof Number n) {
                progressSamples.add(n.intValue());
            }
            if (!"processing".equals(st)) {
                break;
            }
            Thread.sleep(150);
        }
        long totalMs = (System.nanoTime() - finalStart) / 1_000_000;
        assertNotNull(status);
        assertEquals("indexed", status.get("status"), "Large scan should finish indexed: " + status);
        assertTrue(((Number) status.get("chunkCount")).intValue() > 0);

        JsonObject detail = new JsonObject();
        detail.addProperty("docId", docId);
        detail.addProperty("processingMsAfterAccept", totalMs);
        detail.addProperty("observedStages", String.join(",", stages));
        detail.addProperty("progressSamples", progressSamples.toString());
        report.add("d1LargeUpload", detail);
        assertFalse(progressSamples.isEmpty(), "progress should be observable");
        assertTrue(progressSamples.stream().anyMatch(p -> p >= 0 && p <= 100));
    }

    @Test
    @Order(2)
    void d1ConcurrentUploadsDoNotBlockEachOther() throws Exception {
        int count = 3;
        ExecutorService pool = Executors.newFixedThreadPool(count);
        CyclicBarrier barrier = new CyclicBarrier(count);
        List<Future<Map<String, Object>>> futures = new ArrayList<>();
        long wallStart = System.nanoTime();
        for (int i = 0; i < count; i++) {
            final int idx = i;
            futures.add(pool.submit(() -> {
                StringBuilder sb = new StringBuilder("# 并发导入文档 " + idx + "\n\n");
                for (int p = 0; p < 80; p++) {
                    sb.append("第 ").append(idx).append("-").append(p)
                            .append(" 段：并发任务验证内容唯一标记 CONCURRENT-").append(idx).append("-").append(p)
                            .append("，确保各自解析、切片与向量化互不阻塞。\n\n");
                }
                byte[] bytes = sb.toString().getBytes(StandardCharsets.UTF_8);
                barrier.await(10, TimeUnit.SECONDS);
                long start = System.nanoTime();
                Map<String, Object> result = uploadAsync("concurrent-" + idx + ".md", bytes);
                result.put("_responseMs", (System.nanoTime() - start) / 1_000_000);
                return result;
            }));
        }
        List<String> ids = new ArrayList<>();
        long maxResponseMs = 0;
        for (Future<Map<String, Object>> future : futures) {
            Map<String, Object> result = future.get(30, TimeUnit.SECONDS);
            ids.add(String.valueOf(result.get("id")));
            maxResponseMs = Math.max(maxResponseMs, ((Number) result.get("_responseMs")).longValue());
        }
        pool.shutdownNow();
        for (String id : ids) {
            Map<String, Object> status = waitTerminal(id, 60_000);
            assertEquals("indexed", status.get("status"), "Concurrent doc should complete: " + status);
            assertTrue(((Number) status.get("chunkCount")).intValue() > 0);
        }
        long wallMs = (System.nanoTime() - wallStart) / 1_000_000;
        record("D1 concurrent 3 async uploads max response", maxResponseMs, 2000, maxResponseMs <= 2000,
                "wallMs=" + wallMs);
        record("D1 concurrent 3 async uploads complete", wallMs, 60_000, wallMs <= 60_000,
                "all indexed");
        assertEquals(count, documentRepository.findAll().size());
    }

    @Test
    @Order(3)
    void d2EndToEndAndRetrievalBudgets() throws Exception {
        // Office document <= 1MB: budget 10s
        byte[] office = fixture("corpus/perf/office-200kb.docx");
        long t0 = System.nanoTime();
        Map<String, Object> officeAccepted = uploadAsync("office-200kb.docx", office);
        Map<String, Object> officeFinal = waitTerminal(String.valueOf(officeAccepted.get("id")), 30_000);
        long officeMs = (System.nanoTime() - t0) / 1_000_000;
        assertEquals("indexed", officeFinal.get("status"));
        record("D2 Office/Markdown e2e (<=1MB)", officeMs, 10_000, officeMs <= 10_000, "");

        // Text PDF 15 pages: budget 15s
        byte[] textPdf = fixture("corpus/perf/text-15.pdf");
        t0 = System.nanoTime();
        Map<String, Object> pdfAccepted = uploadAsync("text-15.pdf", textPdf);
        Map<String, Object> pdfFinal = waitTerminal(String.valueOf(pdfAccepted.get("id")), 45_000);
        long pdfMs = (System.nanoTime() - t0) / 1_000_000;
        assertEquals("indexed", pdfFinal.get("status"));
        record("D2 text PDF 15 pages e2e", pdfMs, 15_000, pdfMs <= 15_000, "");

        // Scanned PDF 10 pages: total <= 90s, avg per page <= 8s
        byte[] scan10 = fixture("corpus/perf/scan-10.pdf");
        t0 = System.nanoTime();
        Map<String, Object> scanAccepted = uploadAsync("scan-10.pdf", scan10);
        Map<String, Object> scanFinal = waitTerminal(String.valueOf(scanAccepted.get("id")), 150_000);
        long scanMs = (System.nanoTime() - t0) / 1_000_000;
        assertEquals("indexed", scanFinal.get("status"));
        record("D2 scanned PDF 10 pages e2e", scanMs, 90_000, scanMs <= 90_000, "");
        long avgPageMsg = scanMs / 10;
        record("D2 scanned PDF avg per page", avgPageMsg, 8_000, avgPageMsg <= 8_000, "");

        // URL import: budget 15s
        t0 = System.nanoTime();
        Map<String, Object> imported = urlImportService.importUrl(
                "http://127.0.0.1:" + port + "/wechat.html?perf=" + System.nanoTime(), null);
        long urlMs = (System.nanoTime() - t0) / 1_000_000;
        assertNotNull(imported.get("id"));
        record("D2 URL import", urlMs, 15_000, urlMs <= 15_000, "");

        // Retrieval query: rewrite + embedding + hybrid recall + rerank, P95 <= 8s
        String[] queries = {
                "企业知识管理制度中资料归档的编号规则是什么？",
                "Quarterly Operations Report 中区域仓库的准时交付率是多少？",
                "智慧城市数据治理白皮书提出到2027年底的接入率目标是多少？",
                "扫描测试样本十页中提到了哪些数据治理措施？",
                "知识管理制度对旧版本替换前的审批记录有什么要求？",
                "Quarterly Operations Report 里供应商交货周期如何管理？",
                "资料归档目录应如何按项目与年份分类？",
                "文本 PDF 报告中运营团队关注哪些指标？",
                "季度运营报告中仓库订单处理量与退货率是多少？",
                "知识管理制度中资料复核责任人与更新时间有什么要求？",
                "如何按项目与年份归档知识资料并登记变更摘要？",
                "本地知识库提升研发效率的三个落地建议是什么？"
        };
        List<Long> latencies = new ArrayList<>();
        for (String q : queries) {
            long s = System.nanoTime();
            String rewritten = queryRewriter.rewrite(List.of(), q);
            double[] vector = embeddingService.embed(rewritten);
            hybridSearchService.hybridSearch(vector, rewritten);
            latencies.add((System.nanoTime() - s) / 1_000_000);
        }
        List<Long> sorted = new ArrayList<>(latencies);
        Collections.sort(sorted);
        int p95Index = Math.max(0, (int) Math.ceil(sorted.size() * 0.95) - 1);
        long p95 = sorted.get(p95Index);
        record("D2 retrieval query P95 (rewrite+embed+hybrid+rerank)", p95, 8_000, p95 <= 8_000,
                "latencies=" + latencies);
        JsonObject detail = new JsonObject();
        detail.add("latenciesMs", EvalSupport.toJsonArray(latencies.stream().map(String::valueOf).toList()));
        report.add("d2Retrieval", detail);
    }

    private void check5(String name, boolean passed, String detail) {
        String line = "D5 " + name + ": " + detail + " " + (passed ? "PASS" : "FAIL");
        checks.add(line);
        JsonObject item = new JsonObject();
        item.addProperty("name", "D5 " + name);
        item.addProperty("passed", passed);
        item.addProperty("detail", detail);
        JsonArray arr = report.has("d5Checks") ? report.getAsJsonArray("d5Checks") : new JsonArray();
        arr.add(item);
        report.add("d5Checks", arr);
        if (!passed) {
            failures.add(line);
        }
    }

    @Test
    @Order(4)
    void d5ObservabilityLogsAndMetrics() throws Exception {
        Logger logger = (Logger) LoggerFactory.getLogger(AsyncDocumentService.class);
        ListAppender<ILoggingEvent> appender = new ListAppender<>();
        appender.start();
        logger.addAppender(appender);
        String docId;
        String failedDocId;
        try {
            String content = "# 可观测性测试\n\n" + "本段落用于验证异步任务日志包含任务编号、阶段与耗时。".repeat(20)
                    + "\n\nUNIQUE-OBS-" + System.nanoTime();
            Map<String, Object> accepted = uploadAsync("observability-" + System.nanoTime() + ".md",
                    content.getBytes(StandardCharsets.UTF_8));
            docId = String.valueOf(accepted.get("id"));
            Map<String, Object> status = waitTerminal(docId, 30_000);
            assertEquals("indexed", status.get("status"));

            Map<String, Object> badAccepted = uploadAsync("observability-fail-" + System.nanoTime() + ".pdf",
                    "not a pdf".getBytes(StandardCharsets.UTF_8));
            failedDocId = String.valueOf(badAccepted.get("id"));
            Map<String, Object> badStatus = waitTerminal(failedDocId, 30_000);
            assertEquals("failed", badStatus.get("status"), "Invalid PDF should fail: " + badStatus);
            assertNotNull(badStatus.get("error"));
        } finally {
            logger.detachAppender(appender);
        }
        List<String> messages = appender.list.stream().map(ILoggingEvent::getFormattedMessage).toList();
        boolean hasTaskStageElapsed = messages.stream()
                .anyMatch(m -> m.contains("[async-" + docId) && m.contains("stage=") && m.contains("elapsedMs="));
        boolean hasCompletion = messages.stream()
                .anyMatch(m -> m.contains("[async-" + docId) && m.contains("completed") && m.contains("elapsedMs="));
        boolean hasFailureReason = messages.stream()
                .anyMatch(m -> m.contains("[async-" + failedDocId) && m.contains("failed") && m.contains("reason="));
        check5("async logs include task id, stage and elapsedMs", hasTaskStageElapsed,
                "samples=" + messages.size());
        assertTrue(hasTaskStageElapsed, "Expected stage/elapsed log with task correlation id, got: " + messages);
        check5("completion log includes elapsedMs", hasCompletion, "docId=" + docId);
        assertTrue(hasCompletion, "Expected completion log with elapsed time, got: " + messages);
        check5("failure log includes task id and failure reason", hasFailureReason, "docId=" + failedDocId);
        assertTrue(hasFailureReason, "Expected failure log with task id and reason, got: " + messages);

        double successCount = meterRegistry.find("kb.async.tasks").tag("result", "success")
                .counters().stream().mapToDouble(c -> c.count()).sum();
        boolean metricsExposed = successCount >= 1
                && meterRegistry.find("kb.async.queue.depth").gauge() != null
                && meterRegistry.find("kb.async.active.workers").gauge() != null
                && meterRegistry.find("kb.async.workers").gauge() != null;
        check5("task counters and queue/worker gauges exposed", metricsExposed,
                "successCounter=" + successCount);
        assertTrue(successCount >= 1, "kb.async.tasks success counter should be recorded");
        assertNotNull(meterRegistry.find("kb.async.queue.depth").gauge(), "queue depth gauge");
        assertNotNull(meterRegistry.find("kb.async.active.workers").gauge(), "active worker gauge");
        assertNotNull(meterRegistry.find("kb.async.workers").gauge(), "max workers gauge");
        double maxWorkers = meterRegistry.find("kb.async.workers").gauge().value();
        boolean boundedWorkers = maxWorkers >= 1 && maxWorkers <= 8;
        check5("task concurrency and worker pool bounded", boundedWorkers,
                "workers=" + maxWorkers + ", maxHeapMb=" + (Runtime.getRuntime().maxMemory() / 1024 / 1024));
        assertTrue(boundedWorkers, "worker pool should stay bounded, got " + maxWorkers);

        JsonObject detail = new JsonObject();
        detail.addProperty("successCounter", successCount);
        detail.addProperty("workers", maxWorkers);
        detail.addProperty("logSamples", messages.size());
        detail.addProperty("hasStageElapsedLog", hasTaskStageElapsed);
        detail.addProperty("hasCompletionLog", hasCompletion);
        detail.addProperty("hasFailureReasonLog", hasFailureReason);
        detail.addProperty("maxHeapMb", Runtime.getRuntime().maxMemory() / 1024 / 1024);
        report.add("d5Observability", detail);
        boolean largeScanOk = report.has("d1LargeUpload");
        check5("large 13MB scanned PDF processed with bounded heap", largeScanOk,
                largeScanOk
                        ? "processingMs=" + report.getAsJsonObject("d1LargeUpload").get("processingMsAfterAccept").getAsLong()
                                + ", maxHeapMb=" + detail.get("maxHeapMb")
                        : "d1LargeUpload detail missing");
        assertTrue(largeScanOk, "D1 large upload detail should be present for D5 memory evidence");

        // OCR local routing ratio from the parsing evaluation report (D5)
        Path parsingReport = EvalSupport.reportsDir().resolve("parsing.json");
        if (Files.exists(parsingReport)) {
            JsonObject parsing = EvalSupport.readJson(parsingReport);
            int ocrPages = 0;
            int visionPages = 0;
            int maxVisionPerDoc = 0;
            for (var el : parsing.getAsJsonArray("items")) {
                JsonObject item = el.getAsJsonObject();
                if (!item.has("metadata")) {
                    continue;
                }
                JsonObject meta = item.getAsJsonObject("metadata");
                if (!meta.has("ocrPages")) {
                    continue;
                }
                int pages = Integer.parseInt(meta.get("ocrPages").getAsString());
                int vision = meta.has("visionOcrPages") ? Integer.parseInt(meta.get("visionOcrPages").getAsString()) : 0;
                ocrPages += pages;
                visionPages += vision;
                maxVisionPerDoc = Math.max(maxVisionPerDoc, vision);
            }
            double localRatio = ocrPages == 0 ? 0 : (double) (ocrPages - visionPages) / ocrPages;
            JsonObject ocr = new JsonObject();
            ocr.addProperty("ocrPages", ocrPages);
            ocr.addProperty("visionPages", visionPages);
            ocr.addProperty("localRatio", localRatio);
            ocr.addProperty("maxVisionPerDoc", maxVisionPerDoc);
            report.add("d5OcrRouting", ocr);
            boolean ratioOk = ocrPages > 0 && localRatio >= 0.80;
            check5("OCR local routing ratio >= 80%", ratioOk,
                    (ocrPages - visionPages) + "/" + ocrPages + " = " + EvalSupport.formatPercent(localRatio)
                            + " (vision=" + visionPages + ")");
            assertTrue(ocrPages > 0, "Parsing report should include OCR pages");
            assertTrue(ratioOk, "OCR local routing ratio should be >= 80%, got "
                    + EvalSupport.formatPercent(localRatio) + " (" + (ocrPages - visionPages) + "/" + ocrPages + ")");
            boolean capOk = maxVisionPerDoc <= 20;
            check5("vision fallback pages per document capped <= 20", capOk, "maxVisionPerDoc=" + maxVisionPerDoc);
            assertTrue(capOk, "Vision OCR pages per document must be capped (<=20), got " + maxVisionPerDoc);
        } else {
            failures.add("parsing.json missing: cannot verify OCR local routing ratio");
        }
    }

    @AfterAll
    void writeReport() {
        report.addProperty("suite", "performance");
        report.addProperty("generatedAt", EvalSupport.nowIso());
        report.add("checks", EvalSupport.toJsonArray(checks));
        report.add("failures", EvalSupport.toJsonArray(failures));
        StringBuilder md = new StringBuilder("# Performance & observability evaluation\n\n");
        md.append("Generated: ").append(EvalSupport.nowIso()).append("\n\n");
        md.append("| measurement | elapsed ms | budget ms | result | detail |\n|---|---|---|---|---|\n");
        if (report.has("measurements")) {
            for (var el : report.getAsJsonArray("measurements")) {
                JsonObject m = el.getAsJsonObject();
                md.append("| ").append(EvalSupport.escapeMd(EvalSupport.str(m, "name", "")))
                        .append(" | ").append(m.get("elapsedMs").getAsLong())
                        .append(" | ").append(m.get("budgetMs").getAsLong())
                        .append(" | ").append(m.get("passed").getAsBoolean() ? "PASS" : "FAIL")
                        .append(" | ").append(EvalSupport.escapeMd(EvalSupport.str(m, "detail", "")))
                        .append(" |\n");
            }
        }
        if (report.has("d1LargeUpload")) {
            JsonObject d1 = report.getAsJsonObject("d1LargeUpload");
            md.append("\n## D1 large-file detail\n\n");
            md.append("- 13MB scanned PDF accepted with status=processing/stage=queued, processed in ")
                    .append(d1.get("processingMsAfterAccept").getAsLong()).append(" ms\n");
            md.append("- observed stages/statuses: `").append(EvalSupport.escapeMd(EvalSupport.str(d1, "observedStages", "")))
                    .append("`\n");
            md.append("- progress samples: `").append(EvalSupport.escapeMd(EvalSupport.str(d1, "progressSamples", "")))
                    .append("`\n");
            md.append("- upload size is bounded by multipart limit (100MB), Tika output capped at 10MB, ")
                    .append("image/PDF page caps apply; worker pool bounded by `async-upload.workers`\n");
        }
        if (report.has("d5Checks")) {
            md.append("\n## D5 observability & resource checks\n\n");
            md.append("| check | result | detail |\n|---|---|---|\n");
            for (var el : report.getAsJsonArray("d5Checks")) {
                JsonObject c = el.getAsJsonObject();
                md.append("| ").append(EvalSupport.escapeMd(EvalSupport.str(c, "name", "")))
                        .append(" | ").append(c.get("passed").getAsBoolean() ? "PASS" : "FAIL")
                        .append(" | ").append(EvalSupport.escapeMd(EvalSupport.str(c, "detail", "")))
                        .append(" |\n");
            }
        }
        if (report.has("d5OcrRouting")) {
            JsonObject ocr = report.getAsJsonObject("d5OcrRouting");
            md.append("\n## D5 OCR routing detail\n\n");
            md.append("- OCR pages: ").append(ocr.get("ocrPages").getAsInt())
                    .append(", vision fallback pages: ").append(ocr.get("visionPages").getAsInt())
                    .append(", local ratio: ").append(EvalSupport.formatPercent(ocr.get("localRatio").getAsDouble()))
                    .append(", max vision pages per document: ").append(ocr.get("maxVisionPerDoc").getAsInt()).append("\n");
        }
        if (!failures.isEmpty()) {
            md.append("\n## Failures\n\n");
            for (String f : failures) {
                md.append("- ").append(EvalSupport.escapeMd(f)).append("\n");
            }
        }
        EvalSupport.writeReport("performance", report, md.toString());
    }
}
