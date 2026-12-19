package com.ragsprout.agent.eval;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.ragsprout.agent.integration.MilvusVectorClient;
import com.ragsprout.agent.api.controller.DocumentController;
import com.ragsprout.agent.domain.ChatMessage;
import com.ragsprout.agent.domain.RagResponse;
import com.ragsprout.agent.domain.SearchResult;
import com.ragsprout.agent.repository.DocumentRepository;
import com.ragsprout.agent.service.document.FileStorageService;
import com.ragsprout.agent.service.document.UrlImportService;
import com.ragsprout.agent.service.embedding.EmbeddingService;
import com.ragsprout.agent.service.rag.RagService;
import com.ragsprout.agent.service.retrieval.HybridSearchService;
import com.ragsprout.agent.service.rewrite.QueryRewriter;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.ResponseEntity;
import org.springframework.mock.web.MockMultipartFile;
import org.springframework.test.context.ActiveProfiles;

import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Retrieval evaluation on an isolated SQLite DB / Milvus collection:
 * uploads a curated corpus (real + synthetic + URL-imported docs), runs the fixed QA manifest
 * through HybridSearchService, and writes eval/reports/retrieval.{json,md}.
 *
 * Answer/citation evaluation is included when -Deval.answers=true (calls the full RagService;
 * slower because of chat LLM calls).
 */
@SpringBootTest(properties = {
        "milvus.collection-name=kb_eval_retrieval",
        "spring.datasource.url=jdbc:sqlite:target/kb-retrieval-eval.db?busy_timeout=5000&transaction_mode=IMMEDIATE",
        "file.storage.path=target/kb-retrieval-eval-data/",
        "url-import.allow-private-hosts=true"
})
@ActiveProfiles("test")
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class RetrievalEvalTest {

    private static final Pattern DOC_ID_IN_URL = Pattern.compile("/knowledge/([^/]+)/chunks");

    @Autowired private DocumentController documentController;
    @Autowired private UrlImportService urlImportService;
    @Autowired private MilvusVectorClient milvusClient;
    @Autowired private DocumentRepository documentRepository;
    @Autowired private FileStorageService fileStorageService;
    @Autowired private EmbeddingService embeddingService;
    @Autowired private HybridSearchService hybridSearchService;
    @Autowired private RagService ragPipeline;
    @Autowired private QueryRewriter queryRewriter;

    private JsonObject manifest;
    private long uploadElapsedMs;

    private HttpServer server;
    private int port;
    private Path local;
    private final Map<String, String> aliasToId = new LinkedHashMap<>();
    private final Map<String, String> idToAlias = new LinkedHashMap<>();
    private final List<String> uploadFailures = new ArrayList<>();

    @BeforeAll
    void setUp() throws Exception {
        org.junit.jupiter.api.Assumptions.assumeTrue(
                System.getenv("SILICONFLOW_API_KEY") != null
                        && !System.getenv("SILICONFLOW_API_KEY").isBlank(),
                "SILICONFLOW_API_KEY not set, skipping live retrieval/answers eval");
        local = EvalSupport.localRoot();
        purgeAllDocuments();
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        Path urlDir = local.resolve("corpus/synthetic/url");
        server.createContext("/", exchange -> serveFixture(exchange, urlDir));
        server.start();
        port = server.getAddress().getPort();

        manifest = EvalSupport.readJson(local.resolve("manifest/retrieval.json"));
        long uploadStart = System.nanoTime();
        uploadDocuments(manifest.getAsJsonArray("documents"));
        uploadElapsedMs = (System.nanoTime() - uploadStart) / 1_000_000;
    }

    @AfterAll
    void tearDown() {
        if (server != null) {
            server.stop(0);
        }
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

    private void uploadDocuments(JsonArray docs) {
        for (var el : docs) {
            JsonObject doc = el.getAsJsonObject();
            String alias = EvalSupport.str(doc, "alias", "");
            String kind = EvalSupport.str(doc, "kind", "file");
            String relPath = EvalSupport.str(doc, "path", "");
            try {
                String id;
                if ("url".equals(kind)) {
                    String url = EvalSupport.str(doc, "url", "").replace("{{PORT}}", String.valueOf(port));
                    Map<String, Object> result = urlImportService.importUrl(url, null);
                    id = String.valueOf(result.get("id"));
                } else {
                    Path file = local.resolve(relPath);
                    byte[] bytes = Files.readAllBytes(file);
                    String filename = EvalSupport.str(doc, "filename", "");
                    if (filename.isBlank()) {
                        filename = file.getFileName().toString();
                    }
                    MockMultipartFile multipart = new MockMultipartFile("file", filename, null, bytes);
                    ResponseEntity<Map<String, Object>> resp = documentController.uploadDocument(multipart, null, null);
                    Map<String, Object> body = resp.getBody();
                    if (resp.getStatusCode().value() != 200 || body == null) {
                        uploadFailures.add(alias + ": HTTP " + resp.getStatusCode().value());
                        continue;
                    }
                    id = String.valueOf(body.get("id"));
                }
                aliasToId.put(alias, id);
                idToAlias.put(id, alias);
            } catch (Exception e) {
                uploadFailures.add(alias + ": " + e.getMessage());
            }
        }
    }

    private String docIdOf(SearchResult result) {
        if (result.getMetadata() != null) {
            String sourceUrl = result.getMetadata().get("source_url");
            if (sourceUrl != null) {
                Matcher m = DOC_ID_IN_URL.matcher(sourceUrl);
                if (m.find()) {
                    return m.group(1);
                }
            }
        }
        return null;
    }

    @Test
    void evaluateRetrieval() throws Exception {
        JsonArray docs = manifest.getAsJsonArray("documents");
        JsonArray questions = manifest.getAsJsonArray("questions");
        long uploadMs = uploadElapsedMs;

        List<JsonObject> qReports = new ArrayList<>();
        double sumRecall = 0;
        double sumMrr = 0;
        double sumNdcg = 0;
        double sumEvidenceCoverage = 0;
        long totalQueryMs = 0;
        int qCount = 0;

        for (var qel : questions) {
            JsonObject q = qel.getAsJsonObject();
            String qid = EvalSupport.str(q, "id", "?");
            String question = EvalSupport.str(q, "question", "");
            String category = EvalSupport.str(q, "category", "");
            boolean answerable = !q.has("answerable") || q.get("answerable").getAsBoolean();
            if (!answerable) {
                continue; // negative/refusal questions are measured by the answer suite
            }
            List<String> expectedAliases = EvalSupport.strList(q, "expectedDocs");
            List<String> expectedIds = new ArrayList<>();
            for (String alias : expectedAliases) {
                String id = aliasToId.get(alias);
                if (id != null) {
                    expectedIds.add(id);
                }
            }
            List<String> evidencePhrases = EvalSupport.strList(q, "evidencePhrases");

            JsonObject rep = new JsonObject();
            rep.addProperty("id", qid);
            rep.addProperty("category", category);
            rep.addProperty("question", question);
            rep.add("expectedDocs", EvalSupport.toJsonArray(expectedAliases));

            long started = System.nanoTime();
            List<SearchResult> results = List.of();
            String error = null;
            try {
                double[] vector = embeddingService.embedBatch(List.of(question)).get(0);
                results = hybridSearchService.hybridSearch(vector, question);
            } catch (Exception e) {
                error = e.getClass().getSimpleName() + ": " + e.getMessage();
            }
            long elapsedMs = (System.nanoTime() - started) / 1_000_000;
            totalQueryMs += elapsedMs;
            rep.addProperty("elapsedMs", elapsedMs);
            if (error != null) {
                rep.addProperty("error", error);
            }
            qCount++;

            List<String> topAliases = new ArrayList<>();
            List<String> topChunks = new ArrayList<>();
            Set<String> expectedSet = new LinkedHashSet<>(expectedIds);
            Set<String> seenRelevantDocs = new LinkedHashSet<>();
            int firstRank = -1;
            double dcg = 0;
            for (int i = 0; i < results.size() && i < 8; i++) {
                SearchResult r = results.get(i);
                String docId = docIdOf(r);
                String alias = docId == null ? "?" : idToAlias.getOrDefault(docId, docId);
                topAliases.add(alias);
                String content = r.getContent() == null ? "" : r.getContent();
                topChunks.add(content);
                if (docId != null && expectedSet.contains(docId)) {
                    if (firstRank < 0) {
                        firstRank = i + 1;
                    }
                    if (seenRelevantDocs.add(docId)) {
                        dcg += 1.0 / (Math.log(i + 2) / Math.log(2));
                    }
                }
            }
            int expectedCount = Math.max(1, expectedIds.size());
            int foundRelevant = seenRelevantDocs.size();
            double recall = expectedIds.isEmpty() ? 0 : (double) foundRelevant / expectedIds.size();
            double mrr = firstRank < 0 ? 0 : 1.0 / firstRank;
            int idealCount = Math.min(8, expectedCount);
            double idcg = 0;
            for (int i = 0; i < idealCount; i++) {
                idcg += 1.0 / (Math.log(i + 2) / Math.log(2));
            }
            double ndcg = idcg == 0 ? 0 : Math.min(1.0, dcg / idcg);

            String normalizedTop = EvalSupport.normalize(String.join("\n", topChunks));
            List<String> missingEvidence = new ArrayList<>();
            for (String phrase : evidencePhrases) {
                if (!EvalSupport.containsPhrase(normalizedTop, phrase)) {
                    missingEvidence.add(phrase);
                }
            }
            double evidenceCoverage = evidencePhrases.isEmpty() ? 1.0
                    : (double) (evidencePhrases.size() - missingEvidence.size()) / evidencePhrases.size();

            sumRecall += recall;
            sumMrr += mrr;
            sumNdcg += ndcg;
            sumEvidenceCoverage += evidenceCoverage;

            rep.add("topDocs", EvalSupport.toJsonArray(topAliases));
            rep.addProperty("recall", round4(recall));
            rep.addProperty("mrr", round4(mrr));
            rep.addProperty("ndcg", round4(ndcg));
            rep.addProperty("evidenceCoverage", round4(evidenceCoverage));
            if (!missingEvidence.isEmpty()) {
                rep.add("missingEvidence", EvalSupport.toJsonArray(missingEvidence));
            }
            qReports.add(rep);
        }

        // ---- scope-filter checks (docIds attachment semantics) ----
        JsonObject scopeChecks = new JsonObject();
        String scannedId = aliasToId.get("syn:scanned-01");
        String unrelatedId = aliasToId.get("real:pdf_scan-08");
        String scopeQuestion = "智慧城市数据治理白皮书提出到2027年底数据共享平台的接入率目标是多少？";
        boolean scopePassed = false;
        String scopeDetail = "";
        try {
            double[] vec = embeddingService.embedBatch(List.of(scopeQuestion)).get(0);
            List<SearchResult> scoped = hybridSearchService.hybridSearch(vec, scopeQuestion,
                    "doc_id in [\"" + scannedId + "\"]");
            boolean allInScope = !scoped.isEmpty() && scoped.stream().allMatch(r -> scannedId.equals(docIdOf(r)));
            List<SearchResult> other = hybridSearchService.hybridSearch(vec, scopeQuestion,
                    "doc_id in [\"" + unrelatedId + "\"]");
            boolean excluded = other.stream().noneMatch(r -> scannedId.equals(docIdOf(r)));
            scopePassed = scannedId != null && allInScope && excluded;
            scopeDetail = "scopedResults=" + scoped.size() + ", allInScope=" + allInScope
                    + ", unrelatedResults=" + other.size() + ", excluded=" + excluded;
        } catch (Exception e) {
            scopeDetail = "error: " + e.getMessage();
        }
        scopeChecks.addProperty("passed", scopePassed);
        scopeChecks.addProperty("detail", scopeDetail);

        // ---- follow-up rewrite checks (B4: conversational references) ----
        JsonArray followUps = manifest.has("followUps") ? manifest.getAsJsonArray("followUps") : new JsonArray();
        int followUpTotal = 0;
        int followUpHits = 0;
        JsonArray followUpReports = new JsonArray();
        for (var fel : followUps) {
            JsonObject f = fel.getAsJsonObject();
            String fid = EvalSupport.str(f, "id", "?");
            String question = EvalSupport.str(f, "question", "");
            List<ChatMessage> history = new ArrayList<>();
            for (var hel : f.getAsJsonArray("history")) {
                JsonObject h = hel.getAsJsonObject();
                history.add(new ChatMessage(EvalSupport.str(h, "role", "user"), EvalSupport.str(h, "content", "")));
            }
            List<String> expectedAliases = EvalSupport.strList(f, "expectedDocs");
            Set<String> expectedIds = new LinkedHashSet<>();
            for (String alias : expectedAliases) {
                if (aliasToId.get(alias) != null) {
                    expectedIds.add(aliasToId.get(alias));
                }
            }
            JsonObject frep = new JsonObject();
            frep.addProperty("id", fid);
            frep.addProperty("question", question);
            long fs = System.nanoTime();
            boolean hit = false;
            String rewritten = "";
            List<String> top = new ArrayList<>();
            try {
                rewritten = queryRewriter.rewrite(history, question);
                double[] vec = embeddingService.embedBatch(List.of(rewritten)).get(0);
                List<SearchResult> results = hybridSearchService.hybridSearch(vec, rewritten);
                for (int i = 0; i < results.size() && i < 8; i++) {
                    String docId = docIdOf(results.get(i));
                    String alias = docId == null ? "?" : idToAlias.getOrDefault(docId, docId);
                    top.add(alias);
                    if (docId != null && expectedIds.contains(docId)) {
                        hit = true;
                    }
                }
            } catch (Exception e) {
                frep.addProperty("error", e.getMessage());
            }
            long fms = (System.nanoTime() - fs) / 1_000_000;
            followUpTotal++;
            if (hit) {
                followUpHits++;
            }
            frep.addProperty("rewritten", rewritten);
            frep.add("topDocs", EvalSupport.toJsonArray(top));
            frep.addProperty("hit", hit);
            frep.addProperty("elapsedMs", fms);
            followUpReports.add(frep);
        }
        double followUpHitRate = followUpTotal == 0 ? 1.0 : (double) followUpHits / followUpTotal;

        // ---- build report ----
        JsonObject report = new JsonObject();
        report.addProperty("suite", "retrieval");
        report.addProperty("generatedAt", EvalSupport.nowIso());
        JsonObject summary = new JsonObject();
        summary.addProperty("documents", docs.size());
        summary.addProperty("uploadFailures", uploadFailures.size());
        summary.addProperty("uploadElapsedMs", uploadMs);
        summary.addProperty("questions", questions.size());
        summary.addProperty("answerableQuestions", qCount);
        summary.addProperty("negativeQuestions", questions.size() - qCount);
        summary.addProperty("recallAt8", round4(qCount == 0 ? 0 : sumRecall / qCount));
        summary.addProperty("mrrAt8", round4(qCount == 0 ? 0 : sumMrr / qCount));
        summary.addProperty("ndcgAt8", round4(qCount == 0 ? 0 : sumNdcg / qCount));
        summary.addProperty("evidenceCoverage", round4(qCount == 0 ? 0 : sumEvidenceCoverage / qCount));
        summary.addProperty("avgQueryMs", qCount == 0 ? 0 : totalQueryMs / qCount);
        summary.addProperty("scopeFilterPassed", scopePassed);
        summary.add("scopeFilter", scopeChecks);
        summary.addProperty("followUpTotal", followUpTotal);
        summary.addProperty("followUpHitRate", round4(followUpHitRate));
        report.add("followUp", followUpReports);
        report.add("summary", summary);
        report.add("uploadFailures", EvalSupport.toJsonArray(uploadFailures));
        report.add("questions", toArray(qReports));

        StringBuilder md = new StringBuilder();
        md.append("# Retrieval evaluation\n\n");
        md.append("Generated: ").append(EvalSupport.nowIso()).append("\n\n");
        md.append("| metric | value |\n|---|---|\n");
        md.append("| documents uploaded | ").append(docs.size() - uploadFailures.size()).append("/")
                .append(docs.size()).append(" |\n");
        md.append("| upload time | ").append(uploadMs).append(" ms |\n");
        md.append("| questions | ").append(questions.size()).append(" (").append(qCount)
                .append(" answerable + ").append(questions.size() - qCount).append(" negative) |\n");
        md.append("| Recall@8 | ").append(EvalSupport.formatPercent(qCount == 0 ? 0 : sumRecall / qCount))
                .append(" |\n");
        md.append("| MRR@8 | ").append(String.format(java.util.Locale.ROOT, "%.3f", qCount == 0 ? 0 : sumMrr / qCount))
                .append(" |\n");
        md.append("| nDCG@8 | ").append(String.format(java.util.Locale.ROOT, "%.3f", qCount == 0 ? 0 : sumNdcg / qCount))
                .append(" |\n");
        md.append("| evidence phrase coverage@8 | ")
                .append(EvalSupport.formatPercent(qCount == 0 ? 0 : sumEvidenceCoverage / qCount)).append(" |\n");
        md.append("| avg query latency | ").append(qCount == 0 ? 0 : totalQueryMs / qCount).append(" ms |\n");
        md.append("| scope filter | ").append(scopePassed ? "PASS" : "FAIL").append(" (").append(scopeDetail)
                .append(") |\n");
        md.append("| follow-up rewrite hit@8 | ").append(EvalSupport.formatPercent(followUpHitRate))
                .append(" (").append(followUpHits).append("/").append(followUpTotal).append(") |\n\n");
        if (followUpTotal > 0) {
            md.append("## Follow-up rewrites\n\n");
            md.append("| id | question | rewritten | hit | top docs |\n|---|---|---|---|---|\n");
            for (var e : followUpReports) {
                JsonObject fr = e.getAsJsonObject();
                md.append("| ").append(EvalSupport.str(fr, "id", "")).append(" | ")
                        .append(EvalSupport.escapeMd(EvalSupport.str(fr, "question", ""))).append(" | ")
                        .append(EvalSupport.escapeMd(EvalSupport.str(fr, "rewritten", ""))).append(" | ")
                        .append(fr.has("hit") && fr.get("hit").getAsBoolean() ? "yes" : "no").append(" | ")
                        .append(EvalSupport.escapeMd(String.valueOf(fr.get("topDocs")))).append(" |\n");
            }
            md.append("\n");
        }
        md.append("## Questions\n\n");
        md.append("| id | category | recall | mrr | ndcg | evidence | top docs | missing evidence |\n");
        md.append("|---|---|---|---|---|---|---|---|\n");
        for (JsonObject qr : qReports) {
            md.append("| ").append(EvalSupport.str(qr, "id", "")).append(" | ")
                    .append(EvalSupport.str(qr, "category", "")).append(" | ")
                    .append(qr.get("recall").getAsDouble()).append(" | ")
                    .append(qr.get("mrr").getAsDouble()).append(" | ")
                    .append(qr.get("ndcg").getAsDouble()).append(" | ")
                    .append(qr.get("evidenceCoverage").getAsDouble()).append(" | ")
                    .append(EvalSupport.escapeMd(String.valueOf(qr.get("topDocs")))).append(" | ")
                    .append(qr.has("missingEvidence") ? EvalSupport.escapeMd(String.valueOf(qr.get("missingEvidence"))) : "")
                    .append(" |\n");
        }
        if (!uploadFailures.isEmpty()) {
            md.append("\n## Upload failures\n\n");
            for (String f : uploadFailures) {
                md.append("- ").append(EvalSupport.escapeMd(f)).append("\n");
            }
        }
        EvalSupport.writeReport("retrieval", report, md.toString());
        assertTrue(qCount > 0, "retrieval manifest must contain questions");
    }

    @Test
    @EnabledIfSystemProperty(named = "eval.answers", matches = "true")
    void evaluateAnswers() {
        JsonArray questions = manifest.getAsJsonArray("questions");
        List<JsonObject> reports = new ArrayList<>();
        int answerableTotal = 0;
        int allFactsQueries = 0;
        int factTotal = 0;
        int factMatched = 0;
        int citedQueryTotal = 0;
        int citedQueries = 0;
        int citationTotal = 0;
        int citationSupported = 0;
        int citationMappingCorrect = 0;
        int knowledgeIntent = 0;
        int agentIntent = 0;
        int negativeTotal = 0;
        int negativeRefused = 0;
        long totalMs = 0;

        for (var qel : questions) {
            JsonObject q = qel.getAsJsonObject();
            String qid = EvalSupport.str(q, "id", "?");
            String question = EvalSupport.str(q, "question", "");
            String category = EvalSupport.str(q, "category", "");
            boolean answerable = !q.has("answerable") || q.get("answerable").getAsBoolean();
            List<String> expectedAliases = EvalSupport.strList(q, "expectedDocs");
            List<String> expectedIds = new ArrayList<>();
            for (String alias : expectedAliases) {
                String id = aliasToId.get(alias);
                if (id != null) {
                    expectedIds.add(id);
                }
            }
            List<String> evidencePhrases = EvalSupport.strList(q, "evidencePhrases");
            List<String> answerPhrases = EvalSupport.strList(q, "answerPhrases");
            List<String> refusalAnyOf = EvalSupport.strList(q, "refusalAnyOf");

            JsonObject rep = new JsonObject();
            rep.addProperty("id", qid);
            rep.addProperty("category", category);
            rep.addProperty("question", question);
            rep.addProperty("answerable", answerable);

            long started = System.nanoTime();
            RagResponse response = null;
            String error = null;
            try {
                response = ragPipeline.execute(question);
            } catch (Exception e) {
                error = e.getClass().getSimpleName() + ": " + e.getMessage();
            }
            long elapsedMs = (System.nanoTime() - started) / 1_000_000;
            totalMs += elapsedMs;
            rep.addProperty("elapsedMs", elapsedMs);
            if (error != null) {
                rep.addProperty("error", error);
            }
            String answer = response != null && response.getAnswer() != null ? response.getAnswer() : "";
            String normAnswer = EvalSupport.normalize(answer);
            String intent = response != null ? response.getIntent() : null;
            rep.addProperty("intent", intent);
            String snippet = answer.length() > 600 ? answer.substring(0, 600) + "…" : answer;
            rep.addProperty("answerSnippet", snippet);

            List<RagResponse.CitationInfo> citations = response != null && response.getCitations() != null
                    ? response.getCitations() : List.of();
            rep.addProperty("citationCount", citations.size());

            if (answerable) {
                answerableTotal++;
                // 默认链路下知识库问题由统一的 agent loop 处理（intent=agent）；
                // 同时兼容 agent.enabled=false 时的旧链路 knowledge 意图。
                if ("knowledge".equals(intent) || "agent".equals(intent)) {
                    knowledgeIntent++;
                }
                if ("agent".equals(intent)) {
                    agentIntent++;
                }
                int matched = 0;
                List<String> missingFacts = new ArrayList<>();
                for (String phrase : answerPhrases) {
                    if (EvalSupport.containsPhrase(normAnswer, phrase)) {
                        matched++;
                    } else {
                        missingFacts.add(phrase);
                    }
                }
                factTotal += answerPhrases.size();
                factMatched += matched;
                if (matched == answerPhrases.size()) {
                    allFactsQueries++;
                }
                citedQueryTotal++;
                if (!citations.isEmpty()) {
                    citedQueries++;
                }
                int supportedHere = 0;
                List<String> citationProblems = new ArrayList<>();
                for (RagResponse.CitationInfo citation : citations) {
                    citationTotal++;
                    String docId = docIdOfUrl(citation.getSourceUrl());
                    boolean mapOk = docId != null && idToAlias.containsKey(docId);
                    if (mapOk) {
                        citationMappingCorrect++;
                    }
                    boolean docOk = docId != null && expectedIds.contains(docId);
                    String chunkNorm = EvalSupport.normalize(citation.getChunkContent());
                    boolean evidenceOk = false;
                    for (String ev : evidencePhrases) {
                        if (chunkNorm.contains(EvalSupport.normalize(ev))) {
                            evidenceOk = true;
                            break;
                        }
                    }
                    if (docOk && evidenceOk) {
                        citationSupported++;
                        supportedHere++;
                    } else {
                        citationProblems.add("citation#" + citation.getIndex() + " docOk=" + docOk
                                + " evidenceOk=" + evidenceOk + " source=" + citation.getSource());
                    }
                }
                boolean passed = matched == answerPhrases.size() && !citations.isEmpty()
                        && supportedHere == citations.size();
                rep.addProperty("factsMatched", matched);
                rep.addProperty("factsTotal", answerPhrases.size());
                rep.addProperty("citationsSupported", supportedHere);
                rep.addProperty("passed", passed);
                if (!missingFacts.isEmpty()) {
                    rep.add("missingFacts", EvalSupport.toJsonArray(missingFacts));
                }
                if (!citationProblems.isEmpty()) {
                    rep.add("citationProblems", EvalSupport.toJsonArray(citationProblems));
                }
            } else {
                negativeTotal++;
                boolean refusedPhrase = false;
                for (String p : refusalAnyOf) {
                    if (EvalSupport.containsPhrase(normAnswer, p)) {
                        refusedPhrase = true;
                        break;
                    }
                }
                boolean refused = refusedPhrase && citations.isEmpty();
                if (refused) {
                    negativeRefused++;
                }
                rep.addProperty("refused", refused);
                rep.addProperty("passed", refused);
                if (!refused) {
                    rep.addProperty("failReason", "refusalsPhrase=" + refusedPhrase
                            + ", citations=" + citations.size());
                }
            }
            reports.add(rep);
        }

        double factRecall = factTotal == 0 ? 0 : (double) factMatched / factTotal;
        double allFactsRate = answerableTotal == 0 ? 0 : (double) allFactsQueries / answerableTotal;
        double citationSupportRate = citationTotal == 0 ? 0 : (double) citationSupported / citationTotal;
        double citationMappingRate = citationTotal == 0 ? 0 : (double) citationMappingCorrect / citationTotal;
        double citedQueryRate = citedQueryTotal == 0 ? 0 : (double) citedQueries / citedQueryTotal;
        double intentRate = answerableTotal == 0 ? 0 : (double) knowledgeIntent / answerableTotal;
        double agentIntentRate = answerableTotal == 0 ? 0 : (double) agentIntent / answerableTotal;
        double refusalRate = negativeTotal == 0 ? 0 : (double) negativeRefused / negativeTotal;

        JsonObject report = new JsonObject();
        report.addProperty("suite", "answers");
        report.addProperty("generatedAt", EvalSupport.nowIso());
        JsonObject summary = new JsonObject();
        summary.addProperty("answerableQuestions", answerableTotal);
        summary.addProperty("negativeQuestions", negativeTotal);
        summary.addProperty("factPhraseRecall", round4(factRecall));
        summary.addProperty("answerAllFactsRate", round4(allFactsRate));
        summary.addProperty("citedQueryRate", round4(citedQueryRate));
        summary.addProperty("citationSupportRate", round4(citationSupportRate));
        summary.addProperty("citationMappingRate", round4(citationMappingRate));
        summary.addProperty("knowledgeIntentRate", round4(intentRate));
        summary.addProperty("agentIntentRate", round4(agentIntentRate));
        summary.addProperty("refusalRate", round4(refusalRate));
        summary.addProperty("avgElapsedMs", answerableTotal + negativeTotal == 0 ? 0
                : totalMs / (answerableTotal + negativeTotal));
        report.add("summary", summary);
        report.add("questions", toArray(reports));

        StringBuilder md = new StringBuilder();
        md.append("# Answer & citation evaluation\n\n");
        md.append("Generated: ").append(EvalSupport.nowIso()).append("\n\n");
        md.append("| metric | value |\n|---|---|\n");
        md.append("| fact phrase recall | ").append(EvalSupport.formatPercent(factRecall)).append(" |\n");
        md.append("| queries with all facts | ").append(EvalSupport.formatPercent(allFactsRate)).append(" |\n");
        md.append("| queries with citations | ").append(EvalSupport.formatPercent(citedQueryRate)).append(" |\n");
        md.append("| citation support accuracy | ").append(EvalSupport.formatPercent(citationSupportRate))
                .append(" (").append(citationSupported).append("/").append(citationTotal).append(") |\n");
        md.append("| citation source mapping correctness | ")
                .append(EvalSupport.formatPercent(citationMappingRate)).append(" |\n");
        md.append("| knowledge/agent intent rate | ").append(EvalSupport.formatPercent(intentRate))
                .append(" (agent ").append(EvalSupport.formatPercent(agentIntentRate)).append(") |\n");
        md.append("| negative refusal rate | ").append(EvalSupport.formatPercent(refusalRate))
                .append(" (").append(negativeRefused).append("/").append(negativeTotal).append(") |\n");
        md.append("| avg latency | ").append(answerableTotal + negativeTotal == 0 ? 0
                : totalMs / (answerableTotal + negativeTotal)).append(" ms |\n\n");
        md.append("## Questions\n\n");
        md.append("| id | intent | facts | citations supported | refused | passed | fail reason |\n");
        md.append("|---|---|---|---|---|---|---|\n");
        for (JsonObject qr : reports) {
            md.append("| ").append(EvalSupport.str(qr, "id", "")).append(" | ")
                    .append(EvalSupport.str(qr, "intent", "")).append(" | ")
                    .append(qr.has("factsMatched") ? qr.get("factsMatched").getAsString() + "/"
                            + qr.get("factsTotal").getAsString() : "-").append(" | ")
                    .append(qr.has("citationsSupported")
                            ? qr.get("citationsSupported").getAsString() + "/" + qr.get("citationCount").getAsString()
                            : "-").append(" | ")
                    .append(qr.has("refused") ? qr.get("refused").getAsString() : "-").append(" | ")
                    .append(qr.get("passed").getAsString()).append(" | ")
                    .append(EvalSupport.escapeMd(qr.has("failReason") ? qr.get("failReason").getAsString()
                            : (qr.has("missingFacts") ? "missing " + qr.get("missingFacts") : "")))
                    .append(" |\n");
        }
        md.append("\n## Answers\n\n");
        for (JsonObject qr : reports) {
            md.append("### ").append(EvalSupport.str(qr, "id", "")).append(" — ")
                    .append(EvalSupport.str(qr, "question", "")).append("\n\n");
            md.append(EvalSupport.str(qr, "answerSnippet", "")).append("\n\n");
        }
        EvalSupport.writeReport("answers", report, md.toString());
    }

    private static String docIdOfUrl(String sourceUrl) {
        if (sourceUrl == null) {
            return null;
        }
        Matcher m = DOC_ID_IN_URL.matcher(sourceUrl);
        return m.find() ? m.group(1) : null;
    }

    private static JsonArray toArray(List<JsonObject> list) {
        JsonArray arr = new JsonArray();
        for (JsonObject o : list) {
            arr.add(o);
        }
        return arr;
    }

    private static double round4(double v) {
        return Math.round(v * 10000.0) / 10000.0;
    }
}
