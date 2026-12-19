package com.ragsprout.agent.eval;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.ragsprout.agent.integration.MilvusVectorClient;
import com.ragsprout.agent.api.controller.DocumentController;
import com.ragsprout.agent.domain.AgentStep;
import com.ragsprout.agent.domain.RagResponse;
import com.ragsprout.agent.repository.DocumentRepository;
import com.ragsprout.agent.service.document.FileStorageService;
import com.ragsprout.agent.service.rag.RagService;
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

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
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
 * Agentic RAG 评测：在隔离的 SQLite / Milvus 集合中上传自带的 5 篇固定语料，
 * 运行 10 道多跳/对比/汇总/跨来源 + 知识库与业务工具组合问题，校验：
 * - 多跳题实际工具调用次数 >= 2（按 manifest minToolCalls）
 * - 答案事实短语命中
 * - 引用文档映射正确且不越界
 * - 期望工具（如 getOrderStatus / getUserAnnualLeave / search_knowledge）被成功调用
 * - 记录每轮延迟与 token 用量
 * 结果写入 eval/reports/agent.{json,md}。
 *
 * 运行：先加载 .env（需要 SILICONFLOW_API_KEY 与可用的 Milvus），再执行
 *   mvn -q -Dtest=AgentEvalTest -Deval.agent=true test
 */
@SpringBootTest(properties = {
        "milvus.collection-name=kb_eval_agent",
        "spring.datasource.url=jdbc:sqlite:target/kb-agent-eval.db?busy_timeout=5000&transaction_mode=IMMEDIATE",
        "file.storage.path=target/kb-agent-eval-data/",
        "agent.max-steps=6"
})
@ActiveProfiles("test")
@EnabledIfSystemProperty(named = "eval.agent", matches = "true")
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class AgentEvalTest {

    private static final Pattern DOC_ID_IN_URL = Pattern.compile("/knowledge/([^/]+)/chunks");

    @Autowired private DocumentController documentController;
    @Autowired private MilvusVectorClient milvusClient;
    @Autowired private DocumentRepository documentRepository;
    @Autowired private FileStorageService fileStorageService;
    @Autowired private RagService ragPipeline;
    @Autowired private com.ragsprout.agent.config.AgentProperties agentConfig;

    private JsonObject manifest;
    private Path root;
    private final Map<String, String> aliasToId = new LinkedHashMap<>();
    private final Map<String, String> idToAlias = new LinkedHashMap<>();
    private final List<String> uploadFailures = new ArrayList<>();

    @BeforeAll
    void setUp() throws Exception {
        org.junit.jupiter.api.Assumptions.assumeTrue(
                System.getenv("SILICONFLOW_API_KEY") != null && !System.getenv("SILICONFLOW_API_KEY").isBlank(),
                "SILICONFLOW_API_KEY not set, skipping live agent eval");
        root = Paths.get(System.getProperty("eval.agent.root", "eval/agent")).toAbsolutePath().normalize();
        manifest = EvalSupport.readJson(root.resolve("manifest.json"));
        purgeAllDocuments();
        uploadDocuments(manifest.getAsJsonArray("documents"));
    }

    @AfterAll
    void tearDown() {
        purgeAllDocuments();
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
            String filename = EvalSupport.str(doc, "filename", "");
            try {
                Path file = root.resolve(EvalSupport.str(doc, "path", ""));
                byte[] bytes = Files.readAllBytes(file);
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
                String id = String.valueOf(body.get("id"));
                aliasToId.put(alias, id);
                idToAlias.put(id, alias);
            } catch (Exception e) {
                uploadFailures.add(alias + ": " + e.getMessage());
            }
        }
    }

    @Test
    void evaluateAgentMultiStepAnswers() {
        assertTrue(uploadFailures.isEmpty(), "corpus upload failed: " + uploadFailures);
        assertTrue(aliasToId.size() == manifest.getAsJsonArray("documents").size(),
                "all corpus documents should be uploaded");

        JsonArray questions = manifest.getAsJsonArray("questions");
        List<JsonObject> questionReports = new ArrayList<>();
        List<String> failures = new ArrayList<>();
        long totalMs = 0;
        int totalPromptTokens = 0;
        int totalCompletionTokens = 0;
        int passed = 0;

        for (var qel : questions) {
            JsonObject q = qel.getAsJsonObject();
            String qid = EvalSupport.str(q, "id", "?");
            String category = EvalSupport.str(q, "category", "");
            String question = EvalSupport.str(q, "question", "");
            int minToolCalls = q.has("minToolCalls") ? q.get("minToolCalls").getAsInt() : 1;
            List<String> expectedDocs = EvalSupport.strList(q, "expectedDocs");
            List<String> answerPhrases = EvalSupport.strList(q, "answerPhrases");
            List<String> expectedTools = EvalSupport.strList(q, "expectedTools");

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

            JsonObject rep = new JsonObject();
            rep.addProperty("id", qid);
            rep.addProperty("category", category);
            rep.addProperty("question", question);
            rep.addProperty("elapsedMs", elapsedMs);

            String answer = response != null && response.getAnswer() != null ? response.getAnswer() : "";
            rep.addProperty("answer", answer.length() > 1200 ? answer.substring(0, 1200) + "…" : answer);
            if (error != null) {
                rep.addProperty("error", error);
            }
            rep.addProperty("intent", response != null ? response.getIntent() : null);

            List<AgentStep> steps = response != null && response.getSteps() != null
                    ? response.getSteps() : List.of();
            JsonArray stepArray = new JsonArray();
            Set<String> succeededTools = new LinkedHashSet<>();
            int successfulToolCalls = 0;
            for (AgentStep step : steps) {
                JsonObject s = new JsonObject();
                s.addProperty("tool", step.getTool());
                s.addProperty("status", step.getStatus());
                s.addProperty("summary", step.getSummary());
                s.addProperty("error", step.getError());
                s.addProperty("durationMs", step.getDurationMs());
                stepArray.add(s);
                if ("success".equals(step.getStatus()) && step.getTool() != null) {
                    succeededTools.add(step.getTool());
                    successfulToolCalls++;
                }
            }
            rep.add("steps", stepArray);
            rep.addProperty("toolCallCount", successfulToolCalls);
            rep.addProperty("totalToolCalls", steps.size());

            List<String> missingPhrases = new ArrayList<>();
            String normAnswer = EvalSupport.normalize(answer);
            for (String phrase : answerPhrases) {
                if (!EvalSupport.containsPhrase(normAnswer, phrase)) {
                    missingPhrases.add(phrase);
                }
            }

            Set<String> citedAliases = new LinkedHashSet<>();
            boolean citationMappingOk = true;
            List<String> citationSources = new ArrayList<>();
            if (response != null && response.getCitations() != null) {
                Set<Integer> seenIndexes = new LinkedHashSet<>();
                for (RagResponse.CitationInfo citation : response.getCitations()) {
                    citationSources.add(citation.getSource());
                    if (citation.getIndex() == null || !seenIndexes.add(citation.getIndex())) {
                        citationMappingOk = false;
                    }
                    String alias = aliasFromUrl(citation.getSourceUrl());
                    if (alias == null) {
                        // 引用必须映射到本次上传的已知文档（序号/来源映射正确）
                        citationMappingOk = false;
                    } else if (expectedDocs.contains(alias)) {
                        citedAliases.add(alias);
                    }
                }
            }
            List<String> missingDocs = new ArrayList<>(expectedDocs);
            missingDocs.removeAll(citedAliases);

            List<String> missingTools = new ArrayList<>();
            for (String expectedTool : expectedTools) {
                if (!succeededTools.contains(expectedTool)) {
                    missingTools.add(expectedTool);
                }
            }

            JsonArray phrasesArray = new JsonArray();
            missingPhrases.forEach(phrasesArray::add);
            rep.add("missingPhrases", phrasesArray);
            JsonArray missingDocsArray = new JsonArray();
            missingDocs.forEach(missingDocsArray::add);
            rep.add("missingCitedDocs", missingDocsArray);
            JsonArray missingToolsArray = new JsonArray();
            missingTools.forEach(missingToolsArray::add);
            rep.add("missingTools", missingToolsArray);
            rep.addProperty("citationMappingOk", citationMappingOk);

            List<String> reasons = new ArrayList<>();
            if (error != null) {
                reasons.add("error: " + error);
            }
            if (!"agent".equals(response != null ? response.getIntent() : null)) {
                reasons.add("intent != agent");
            }
            if (successfulToolCalls < minToolCalls) {
                reasons.add("successful tool calls " + successfulToolCalls + " < " + minToolCalls);
            }
            if (!missingPhrases.isEmpty()) {
                reasons.add("missing phrases " + missingPhrases);
            }
            if (!missingDocs.isEmpty()) {
                reasons.add("missing cited docs " + missingDocs);
            }
            if (!citationMappingOk) {
                reasons.add("citation mapping invalid");
            }
            if (!missingTools.isEmpty()) {
                reasons.add("missing tools " + missingTools);
            }
            boolean ok = reasons.isEmpty();
            if (ok) {
                passed++;
            } else {
                failures.add(qid + ": " + String.join("; ", reasons));
            }
            rep.addProperty("passed", ok);
            if (!ok) {
                rep.addProperty("failureReason", String.join("; ", reasons));
            }
            if (response != null && response.getUsage() != null) {
                totalPromptTokens += response.getUsage().getPromptTokens();
                totalCompletionTokens += response.getUsage().getCompletionTokens();
                rep.addProperty("promptTokens", response.getUsage().getPromptTokens());
                rep.addProperty("completionTokens", response.getUsage().getCompletionTokens());
            }
            questionReports.add(rep);
        }

        JsonObject report = new JsonObject();
        report.addProperty("version", "1.0");
        report.addProperty("generatedAt", EvalSupport.nowIso());
        report.addProperty("model", agentConfig.getModel());
        report.addProperty("questionCount", questionReports.size());
        report.addProperty("passed", passed);
        report.addProperty("failed", questionReports.size() - passed);
        report.addProperty("totalElapsedMs", totalMs);
        report.addProperty("avgElapsedMs", questionReports.isEmpty() ? 0 : totalMs / questionReports.size());
        report.addProperty("totalPromptTokens", totalPromptTokens);
        report.addProperty("totalCompletionTokens", totalCompletionTokens);
        report.add("questions", EvalSupport.toObjectArray(questionReports));

        StringBuilder md = new StringBuilder();
        md.append("# Agent RAG 评测报告\n\n");
        md.append("- 时间：").append(EvalSupport.nowIso()).append("\n");
        md.append("- 模型：").append(agentConfig.getModel()).append("\n");
        md.append("- 题目：").append(questionReports.size())
                .append("（通过 ").append(passed).append("）\n");
        md.append("- 平均延迟：").append(questionReports.isEmpty() ? 0 : totalMs / questionReports.size()).append(" ms\n");
        md.append("- Token 合计：prompt ").append(totalPromptTokens)
                .append(" / completion ").append(totalCompletionTokens).append("\n\n");
        md.append("| 题目 | 类别 | 工具调用 | 延迟(ms) | 结果 | 失败原因 |\n");
        md.append("|---|---|---|---|---|---|\n");
        for (JsonObject rep : questionReports) {
            md.append("| ").append(EvalSupport.escapeMd(EvalSupport.str(rep, "id", "")))
                    .append(" | ").append(EvalSupport.escapeMd(EvalSupport.str(rep, "category", "")))
                    .append(" | ").append(rep.get("toolCallCount").getAsInt())
                    .append(" | ").append(rep.get("elapsedMs").getAsInt())
                    .append(" | ").append(rep.get("passed").getAsBoolean() ? "PASS" : "FAIL")
                    .append(" | ").append(EvalSupport.escapeMd(EvalSupport.str(rep, "failureReason", "")))
                    .append(" |\n");
        }
        EvalSupport.writeReport("agent", report, md.toString());

        assertTrue(failures.isEmpty(), "agent eval failures: " + failures);
    }

    private String aliasFromUrl(String sourceUrl) {
        if (sourceUrl == null) {
            return null;
        }
        Matcher m = DOC_ID_IN_URL.matcher(sourceUrl);
        if (!m.find()) {
            return null;
        }
        return idToAlias.get(m.group(1));
    }
}
