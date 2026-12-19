package com.ragsprout.agent.eval;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.ragsprout.agent.integration.MilvusVectorClient;
import com.ragsprout.agent.config.UrlImportProperties;
import com.ragsprout.agent.common.exception.RagException;
import com.ragsprout.agent.repository.DocumentRepository;
import com.ragsprout.agent.service.document.FileStorageService;
import com.ragsprout.agent.service.document.UrlImportService;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.ActiveProfiles;

import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * URL import evaluation: serves the synthetic HTML fixtures from a local HTTP server
 * (test profile allows private hosts; SSRF blocking is verified by toggling the config flag),
 * imports each page through {@link UrlImportService} into the isolated test collection,
 * and writes eval/reports/url-import.{json,md}.
 */
@SpringBootTest
@ActiveProfiles("test")
class UrlImportEvalTest {

    @Autowired
    private UrlImportService urlImportService;

    @Autowired
    private DocumentRepository documentRepository;

    @Autowired
    private FileStorageService fileStorageService;

    @Autowired
    private MilvusVectorClient milvusClient;

    @Autowired
    private UrlImportProperties urlImportConfig;

    private HttpServer server;
    private int port;
    private Path fixtureDir;

    @BeforeEach
    void setUp() throws Exception {
        fixtureDir = EvalSupport.localRoot().resolve("corpus/synthetic/url");
        cleanupImportedDocs();
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", this::handle);
        server.start();
        port = server.getAddress().getPort();
    }

    @AfterEach
    void tearDown() {
        if (server != null) {
            server.stop(0);
        }
        cleanupImportedDocs();
    }

    private void handle(HttpExchange exchange) throws IOException {
        String path = exchange.getRequestURI().getPath();
        String name = path.startsWith("/") ? path.substring(1) : path;
        if (name.equals("server-error")) {
            byte[] body = "Internal Server Error".getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "text/html; charset=utf-8");
            exchange.sendResponseHeaders(500, body.length);
            try (OutputStream os = exchange.getResponseBody()) {
                os.write(body);
            }
            return;
        }
        if (name.isEmpty() || name.contains("..") || name.contains("/") || name.contains("\\")) {
            exchange.sendResponseHeaders(404, -1);
            exchange.close();
            return;
        }
        Path file = fixtureDir.resolve(name);
        if (!Files.exists(file)) {
            byte[] body = "Not Found".getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(404, body.length);
            try (OutputStream os = exchange.getResponseBody()) {
                os.write(body);
            }
            return;
        }
        byte[] content = Files.readAllBytes(file);
        exchange.getResponseHeaders().add("Content-Type", "text/html; charset=utf-8");
        exchange.sendResponseHeaders(200, content.length);
        try (OutputStream os = exchange.getResponseBody()) {
            os.write(content);
        }
    }

    private void cleanupImportedDocs() {
        for (Map<String, Object> row : documentRepository.findAll()) {
            if (!UrlImportService.SOURCE_NAME.equals(row.get("source"))) {
                continue;
            }
            String docId = String.valueOf(row.get("doc_id"));
            try {
                milvusClient.deleteByDocId(docId);
            } catch (Exception ignored) {
                // best effort cleanup
            }
            Object filePath = row.get("file_path");
            if (filePath != null && !String.valueOf(filePath).isBlank()) {
                try {
                    fileStorageService.delete(String.valueOf(filePath));
                } catch (Exception ignored) {
                    // best effort cleanup
                }
            }
            try {
                documentRepository.delete(docId);
            } catch (Exception ignored) {
                // best effort cleanup
            }
        }
    }

    @Test
    void evaluateUrlImport() throws Exception {
        JsonObject manifest = EvalSupport.readJson(EvalSupport.localRoot().resolve("manifest/synthetic.json"));
        JsonArray allItems = manifest.getAsJsonArray("items");
        List<JsonObject> reports = new ArrayList<>();
        int totalValid = 0;
        int passedValid = 0;
        int phraseTotal = 0;
        int phraseMatched = 0;
        int metaTotal = 0;
        int metaPassed = 0;
        int totalErrorCases = 0;
        int passedErrorCases = 0;
        long totalMs = 0;

        for (JsonElement el : allItems) {
            JsonObject item = el.getAsJsonObject();
            String category = EvalSupport.str(item, "category", "");
            if (!category.startsWith("url")) {
                continue;
            }
            String id = EvalSupport.str(item, "id", "?");
            String url = EvalSupport.str(item, "url", "").replace("{{PORT}}", String.valueOf(port));
            JsonObject expect = item.getAsJsonObject("expect");
            boolean expectSuccess = !expect.has("shouldSucceed") || expect.get("shouldSucceed").getAsBoolean();
            List<String> requiredPhrases = EvalSupport.strList(expect, "requiredPhrases");
            List<String> forbiddenPhrases = EvalSupport.strList(expect, "forbiddenPhrases");
            JsonObject expectedMeta = expect.has("meta") ? expect.getAsJsonObject("meta") : new JsonObject();

            JsonObject rep = new JsonObject();
            rep.addProperty("id", id);
            rep.addProperty("url", url);
            rep.addProperty("expectSuccess", expectSuccess);

            Map<String, Object> result = null;
            String errorCode = null;
            String errorMessage = null;
            long started = System.nanoTime();
            try {
                result = urlImportService.importUrl(url, null);
            } catch (RagException e) {
                errorCode = e.getErrorCode();
                errorMessage = e.getErrorMessage();
            } catch (Exception e) {
                errorCode = e.getClass().getSimpleName();
                errorMessage = e.getMessage();
            }
            long elapsedMs = (System.nanoTime() - started) / 1_000_000;
            totalMs += elapsedMs;
            rep.addProperty("elapsedMs", elapsedMs);
            if (errorCode != null) {
                rep.addProperty("errorCode", errorCode);
                rep.addProperty("errorMessage", errorMessage == null ? "" : errorMessage);
            }

            if (!expectSuccess) {
                totalErrorCases++;
                boolean passed = result == null && errorCode != null
                        && errorMessage != null && !errorMessage.isBlank();
                if (passed) {
                    passedErrorCases++;
                }
                rep.addProperty("passed", passed);
                if (!passed) {
                    rep.addProperty("failReason", "expected graceful failure, got result=" + result);
                }
                reports.add(rep);
                continue;
            }

            totalValid++;
            boolean success = result != null;
            rep.addProperty("success", success);
            if (!success) {
                rep.addProperty("passed", false);
                rep.addProperty("failReason", "import failed: " + errorMessage);
                reports.add(rep);
                phraseTotal += requiredPhrases.size();
                metaTotal += expectedMeta.size();
                continue;
            }
            String docId = String.valueOf(result.get("id"));
            rep.addProperty("docId", docId);
            String content = "";
            String filePath = documentRepository.findFilePath(docId);
            if (filePath != null && !filePath.isBlank()) {
                content = new String(fileStorageService.readBytes(filePath), StandardCharsets.UTF_8);
            }
            String normalized = EvalSupport.normalize(content);
            rep.addProperty("chars", content.length());
            rep.addProperty("name", String.valueOf(result.get("name")));

            List<String> missing = new ArrayList<>();
            int matched = 0;
            for (String phrase : requiredPhrases) {
                if (EvalSupport.containsPhrase(normalized, phrase)) {
                    matched++;
                } else {
                    missing.add(phrase);
                }
            }
            List<String> forbiddenFound = new ArrayList<>();
            for (String phrase : forbiddenPhrases) {
                if (EvalSupport.containsPhrase(normalized, phrase)) {
                    forbiddenFound.add(phrase);
                }
            }
            List<String> metaFailures = new ArrayList<>();
            for (Map.Entry<String, JsonElement> e : expectedMeta.entrySet()) {
                metaTotal++;
                String key = e.getKey();
                String expected = e.getValue().getAsString();
                Object actual = result.get(key);
                if (actual == null || !EvalSupport.containsPhrase(EvalSupport.normalize(String.valueOf(actual)),
                        expected)) {
                    metaFailures.add(key + "=" + actual + " (expected contains " + expected + ")");
                } else {
                    metaPassed++;
                }
            }
            boolean duplicatePassed = true;
            if ("syn:url-wechat".equals(id)) {
                Map<String, Object> dup = urlImportService.importUrl(url, null);
                duplicatePassed = Boolean.TRUE.equals(dup.get("duplicate"))
                        && docId.equals(String.valueOf(dup.get("id")));
                rep.addProperty("duplicateIdempotent", duplicatePassed);
            }
            boolean passed = missing.isEmpty() && forbiddenFound.isEmpty() && metaFailures.isEmpty()
                    && duplicatePassed;
            if (passed) {
                passedValid++;
            }
            phraseTotal += requiredPhrases.size();
            phraseMatched += matched;
            rep.addProperty("passed", passed);
            rep.addProperty("phraseMatched", matched);
            rep.addProperty("phraseTotal", requiredPhrases.size());
            if (!missing.isEmpty()) {
                rep.add("missingPhrases", EvalSupport.toJsonArray(missing));
            }
            if (!forbiddenFound.isEmpty()) {
                rep.add("forbiddenFound", EvalSupport.toJsonArray(forbiddenFound));
            }
            if (!metaFailures.isEmpty()) {
                rep.add("metaFailures", EvalSupport.toJsonArray(metaFailures));
            }
            if (!passed) {
                List<String> parts = new ArrayList<>();
                if (!missing.isEmpty()) {
                    parts.add("missing " + missing);
                }
                if (!forbiddenFound.isEmpty()) {
                    parts.add("forbidden " + forbiddenFound);
                }
                if (!metaFailures.isEmpty()) {
                    parts.add("meta " + metaFailures);
                }
                if (!duplicatePassed) {
                    parts.add("duplicate import not idempotent");
                }
                rep.addProperty("failReason", String.join("; ", parts));
            }
            reports.add(rep);
        }

        // ---- SSRF / scheme validation checks ----
        List<JsonObject> securityChecks = new ArrayList<>();
        boolean originalAllow = urlImportConfig.isAllowPrivateHosts();
        try {
            urlImportConfig.setAllowPrivateHosts(false);
            securityChecks.add(expectError("ssrf-loopback", "http://127.0.0.1:" + port + "/wechat.html?ssrf=1",
                    "URL_BLOCKED"));
            securityChecks.add(expectError("ssrf-localhost-name", "http://localhost:" + port + "/wechat.html",
                    "URL_BLOCKED"));
            securityChecks.add(expectError("ssrf-metadata-ip", "http://169.254.169.254/latest/meta-data",
                    "URL_BLOCKED"));
            securityChecks.add(expectError("invalid-scheme", "file:///C:/Windows/win.ini", "INVALID_URL"));
            securityChecks.add(expectError("invalid-empty", "   ", "INVALID_URL"));
        } finally {
            urlImportConfig.setAllowPrivateHosts(originalAllow);
        }
        securityChecks.add(expectError("http-500", "http://127.0.0.1:" + port + "/server-error",
                "URL_FETCH_FAILED"));
        boolean securityPassed = securityChecks.stream().allMatch(c -> c.get("passed").getAsBoolean());

        JsonObject report = new JsonObject();
        report.addProperty("suite", "url-import");
        report.addProperty("generatedAt", EvalSupport.nowIso());
        JsonObject summary = new JsonObject();
        summary.addProperty("validTotal", totalValid);
        summary.addProperty("validPassed", passedValid);
        summary.addProperty("phraseRecall",
                round4(phraseTotal == 0 ? 1.0 : (double) phraseMatched / phraseTotal));
        summary.addProperty("metaAccuracy", round4(metaTotal == 0 ? 1.0 : (double) metaPassed / metaTotal));
        summary.addProperty("errorCasesTotal", totalErrorCases);
        summary.addProperty("errorCasesPassed", passedErrorCases);
        summary.addProperty("securityChecksPassed", securityPassed);
        summary.addProperty("totalElapsedMs", totalMs);
        report.add("summary", summary);
        report.add("items", toArray(reports));
        report.add("securityChecks", toArray(securityChecks));

        StringBuilder md = new StringBuilder();
        md.append("# URL import evaluation\n\n");
        md.append("Generated: ").append(EvalSupport.nowIso()).append("\n\n");
        md.append("| metric | value |\n|---|---|\n");
        md.append("| valid pages passed | ").append(passedValid).append("/").append(totalValid).append(" |\n");
        md.append("| phrase recall | ")
                .append(EvalSupport.formatPercent(phraseTotal == 0 ? 1.0 : (double) phraseMatched / phraseTotal))
                .append(" |\n");
        md.append("| metadata accuracy | ")
                .append(EvalSupport.formatPercent(metaTotal == 0 ? 1.0 : (double) metaPassed / metaTotal))
                .append(" |\n");
        md.append("| invalid pages handled | ").append(passedErrorCases).append("/").append(totalErrorCases)
                .append(" |\n");
        md.append("| security checks | ").append(securityPassed ? "PASS" : "FAIL").append(" |\n\n");
        md.append("## Items\n\n");
        for (JsonObject it : reports) {
            md.append("- `").append(EvalSupport.str(it, "id", "?"))
                    .append("` [").append(EvalSupport.str(it, "passed", "false")).append("] ")
                    .append(EvalSupport.str(it, "passed", "false").equals("true")
                            ? "ok (" + EvalSupport.str(it, "elapsedMs", "?") + " ms)"
                            : EvalSupport.escapeMd(EvalSupport.str(it, "failReason", "")))
                    .append("\n");
        }
        md.append("\n## Security & error checks\n\n");
        for (JsonObject c : securityChecks) {
            md.append("- `").append(EvalSupport.str(c, "name", "?")).append("`: ")
                    .append(EvalSupport.str(c, "passed", "false")).append(" ")
                    .append(EvalSupport.escapeMd(EvalSupport.str(c, "detail", ""))).append("\n");
        }
        EvalSupport.writeReport("url-import", report, md.toString());

        assertTrue(totalValid > 0, "url manifest must contain valid fixtures");
    }

    private JsonObject expectError(String name, String url, String expectedCode) {
        JsonObject check = new JsonObject();
        check.addProperty("name", name);
        check.addProperty("url", url);
        check.addProperty("expectedCode", expectedCode);
        try {
            urlImportService.importUrl(url, null);
            check.addProperty("passed", false);
            check.addProperty("detail", "expected failure " + expectedCode + " but import succeeded");
        } catch (RagException e) {
            boolean ok = expectedCode.equals(e.getErrorCode());
            check.addProperty("passed", ok);
            check.addProperty("actualCode", e.getErrorCode());
            check.addProperty("detail", e.getErrorMessage());
        } catch (Exception e) {
            check.addProperty("passed", false);
            check.addProperty("detail", e.getClass().getSimpleName() + ": " + e.getMessage());
        }
        return check;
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
