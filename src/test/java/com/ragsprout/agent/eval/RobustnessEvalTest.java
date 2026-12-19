package com.ragsprout.agent.eval;

import com.google.gson.JsonObject;
import com.ragsprout.agent.integration.MilvusVectorClient;
import com.ragsprout.agent.integration.SiliconFlowClient;
import com.ragsprout.agent.config.SiliconFlowProperties;
import com.ragsprout.agent.api.controller.AsyncDocumentController;
import com.ragsprout.agent.api.controller.DocumentController;
import com.ragsprout.agent.common.exception.RagException;
import com.ragsprout.agent.domain.SearchResult;
import com.ragsprout.agent.repository.DocumentRepository;
import com.ragsprout.agent.service.document.AsyncDocumentService;
import com.ragsprout.agent.service.document.FileStorageService;
import com.ragsprout.agent.service.embedding.EmbeddingService;
import com.ragsprout.agent.service.embedding.EmbeddingServiceImpl;
import com.ragsprout.agent.service.retrieval.HybridSearchService;
import com.ragsprout.agent.service.retrieval.RerankerService;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.MediaType;
import org.springframework.mock.web.MockMultipartFile;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.web.servlet.MockMvc;

import java.nio.charset.StandardCharsets;
import java.util.*;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * B5 retrieval robustness checks: repeat consistency, rerank fallback, embedding error surface,
 * dirty results after delete/reindex, empty/overlong query validation.
 * Writes eval/reports/robustness.{json,md}.
 */
@SpringBootTest(properties = {
        "milvus.collection-name=kb_eval_robustness",
        "spring.datasource.url=jdbc:sqlite:target/kb-robustness-eval.db?busy_timeout=5000&transaction_mode=IMMEDIATE",
        "file.storage.path=target/kb-robustness-eval-data/",
        "url-import.allow-private-hosts=true",
        "async-upload.workers=2"
})
@ActiveProfiles("test")
@AutoConfigureMockMvc
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class RobustnessEvalTest {

    @Autowired private MockMvc mockMvc;
    @Autowired private DocumentController documentController;
    @Autowired private AsyncDocumentController asyncDocumentController;
    @Autowired private AsyncDocumentService asyncDocumentService;
    @Autowired private MilvusVectorClient milvusClient;
    @Autowired private DocumentRepository documentRepository;
    @Autowired private FileStorageService fileStorageService;
    @Autowired private EmbeddingService embeddingService;
    @Autowired private HybridSearchService hybridSearchService;

    private final JsonObject report = new JsonObject();
    private final List<JsonObject> checks = new ArrayList<>();

    @BeforeAll
    void setUp() {
        purgeAllDocuments();
    }

    @AfterAll
    void tearDown() {
        purgeAllDocuments();
        report.addProperty("suite", "robustness");
        report.addProperty("generatedAt", EvalSupport.nowIso());
        report.add("checks", EvalSupport.toObjectArray(checks));
        StringBuilder md = new StringBuilder("# Retrieval robustness evaluation (B5)\n\n");
        md.append("Generated: ").append(EvalSupport.nowIso()).append("\n\n");
        md.append("| check | result | detail |\n|---|---|---|\n");
        for (JsonObject c : checks) {
            md.append("| ").append(EvalSupport.escapeMd(EvalSupport.str(c, "name", "")))
                    .append(" | ").append(c.get("passed").getAsBoolean() ? "PASS" : "FAIL")
                    .append(" | ").append(EvalSupport.escapeMd(EvalSupport.str(c, "detail", "")))
                    .append(" |\n");
        }
        EvalSupport.writeReport("robustness", report, md.toString());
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

    private void check(String name, boolean condition, String detail) {
        JsonObject item = new JsonObject();
        item.addProperty("name", name);
        item.addProperty("passed", condition);
        item.addProperty("detail", detail == null ? "" : detail);
        checks.add(item);
        if (!condition) {
            fail(name + ": " + detail);
        }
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
        fail("timed out waiting for " + docId + ": " + last);
        return last;
    }

    private String docIdOf(SearchResult r) {
        return r.getMetadata() == null ? null : r.getMetadata().get("doc_id");
    }

    @Test
    void b5RepeatConsistencyRerankFallbackEmbeddingErrorAndValidation() throws Exception {
        String tag = String.valueOf(System.nanoTime());
        String content = "# 鲁棒性测试文档\n\n鲁棒性唯一标识 RB-MARK-" + tag + "，\n\n"
                + "本段落用于验证检索重复一致性、重建索引与删除后的结果清洁性。".repeat(30);
        MockMultipartFile file = new MockMultipartFile("file", "robust-" + tag + ".md", "text/markdown",
                content.getBytes(StandardCharsets.UTF_8));
        Map<String, Object> uploaded = documentController.uploadDocument(file, null, null).getBody();
        assertNotNull(uploaded);
        String docId = String.valueOf(uploaded.get("id"));
        check("B5 sync upload indexed", Boolean.TRUE.equals(uploaded.get("indexed")), String.valueOf(uploaded));

        String query = "鲁棒性唯一标识 RB-MARK-" + tag;
        double[] vector = embeddingService.embed(query);
        List<SearchResult> run1 = hybridSearchService.hybridSearch(vector, query);
        List<SearchResult> run2 = hybridSearchService.hybridSearch(vector, query);
        List<String> ids1 = run1.stream().limit(8).map(SearchResult::getChunkId).toList();
        List<String> ids2 = run2.stream().limit(8).map(SearchResult::getChunkId).toList();
        int compared = Math.max(ids1.size(), ids2.size());
        int same = 0;
        for (int i = 0; i < compared; i++) {
            String a = i < ids1.size() ? ids1.get(i) : null;
            String b = i < ids2.size() ? ids2.get(i) : null;
            if (Objects.equals(a, b)) {
                same++;
            }
        }
        double consistency = compared == 0 ? 1.0 : (double) same / compared;
        check("B5 repeated query result consistency >= 98%", consistency >= 0.98 && !ids1.isEmpty(),
                "consistency=" + consistency + ", ids1=" + ids1 + ", ids2=" + ids2);
        report.addProperty("repeatConsistency", consistency);

        // rerank failure falls back to fused order (unit, mocked client)
        SiliconFlowClient mockClient = mock(SiliconFlowClient.class);
        when(mockClient.rerank(anyString(), anyList(), anyInt()))
                .thenThrow(new RuntimeException("rerank simulated failure"));
        RerankerService reranker = new RerankerService(mockClient);
        List<SearchResult> candidates = new ArrayList<>();
        for (int i = 0; i < 4; i++) {
            SearchResult sr = new SearchResult();
            sr.setChunkId("c" + i);
            sr.setContent("content-" + i);
            sr.setScore(1.0 - i * 0.1);
            candidates.add(sr);
        }
        List<SearchResult> fallback = reranker.rerank("q", candidates, 3);
        check("B5 rerank failure falls back to fused order",
                fallback.size() == 3 && fallback.get(0).getChunkId().equals("c0")
                        && fallback.get(1).getChunkId().equals("c1")
                        && fallback.get(2).getChunkId().equals("c2"),
                "fallback=" + fallback.stream().map(SearchResult::getChunkId).toList());

        // embedding failure exposes typed error
        SiliconFlowClient failingClient = mock(SiliconFlowClient.class);
        when(failingClient.embed(anyList())).thenThrow(new RuntimeException("embed simulated failure"));
        SiliconFlowProperties cfg = new SiliconFlowProperties();
        EmbeddingServiceImpl failingEmbedding = new EmbeddingServiceImpl(failingClient, cfg);
        try {
            failingEmbedding.embedBatch(List.of("x", "y"));
            check("B5 embedding failure raises EMBEDDING_ERROR", false, "no exception");
        } catch (RagException e) {
            check("B5 embedding failure raises EMBEDDING_ERROR",
                    "EMBEDDING_ERROR".equals(e.getErrorCode()), e.getErrorCode() + ": " + e.getErrorMessage());
        }

        // empty / overlong query validation (HTTP 400)
        int blankStatus = mockMvc.perform(post("/api/rag/query").contentType(MediaType.APPLICATION_JSON)
                        .content("{\"question\":\"   \"}"))
                .andReturn().getResponse().getStatus();
        int longStatus = mockMvc.perform(post("/api/rag/query").contentType(MediaType.APPLICATION_JSON)
                        .content("{\"question\":\"" + "a".repeat(2001) + "\"}"))
                .andReturn().getResponse().getStatus();
        check("B5 blank/overlong query validation returns 400", blankStatus == 400 && longStatus == 400,
                "blank=" + blankStatus + ", long=" + longStatus);

        // reindex -> no duplicate/dirty results
        asyncDocumentController.reindexAsync(docId);
        Map<String, Object> reindexed = waitTerminal(docId, 30_000);
        check("B5 reindex completes indexed", "indexed".equals(reindexed.get("status")), String.valueOf(reindexed));
        List<SearchResult> afterReindex = hybridSearchService.hybridSearch(vector, query);
        boolean onlyThisDoc = !afterReindex.isEmpty()
                && afterReindex.stream().allMatch(r -> docId.equals(docIdOf(r)));
        Set<String> chunkIds = new HashSet<>();
        for (SearchResult r : afterReindex) {
            chunkIds.add(r.getChunkId());
        }
        int milvusCount = milvusClient.queryByDocId(docId).size();
        int chunkCount = ((Number) reindexed.get("chunkCount")).intValue();
        check("B5 reindex leaves no dirty/duplicate hits",
                onlyThisDoc && chunkIds.size() == afterReindex.size()
                        && milvusCount == chunkCount
                        && documentRepository.findChunkOrder(docId).size() == chunkCount,
                "hits=" + afterReindex.size() + ", uniqueChunks=" + chunkIds.size()
                        + ", milvus=" + milvusCount + ", chunkCount=" + chunkCount);

        // delete -> no residual hits
        documentController.deleteDocument(docId);
        List<SearchResult> afterDelete = hybridSearchService.hybridSearch(vector, query);
        boolean noneFromDeleted = afterDelete.stream().noneMatch(r -> docId.equals(docIdOf(r)));
        check("B5 delete leaves no dirty search hits",
                noneFromDeleted && milvusClient.queryByDocId(docId).isEmpty()
                        && documentRepository.findById(docId) == null,
                "afterDeleteHits=" + afterDelete.size());
    }
}
