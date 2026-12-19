package com.ragsprout.agent.eval;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.ragsprout.agent.integration.MilvusVectorClient;
import com.ragsprout.agent.repository.DocumentRepository;
import com.ragsprout.agent.service.document.FileStorageService;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.MethodOrderer;
import org.junit.jupiter.api.Order;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import org.junit.jupiter.api.TestMethodOrder;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.MediaType;
import org.springframework.mock.web.MockMultipartFile;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;

import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.*;

import static org.junit.jupiter.api.Assertions.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * Knowledge-base management API evaluation for C1-C4 (plus a few B5/UX server checks).
 * Writes eval/reports/management.{json,md}.
 */
@SpringBootTest(properties = {
        "milvus.collection-name=kb_eval_management",
        "spring.datasource.url=jdbc:sqlite:target/kb-management-eval.db?busy_timeout=5000&transaction_mode=IMMEDIATE",
        "file.storage.path=target/kb-management-eval-data/",
        "url-import.allow-private-hosts=true",
        "async-upload.workers=3",
        "async-upload.queue-capacity=30"
})
@ActiveProfiles("test")
@AutoConfigureMockMvc
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
class ManagementEvalTest {

    @Autowired private MockMvc mockMvc;
    @Autowired private MilvusVectorClient milvusClient;
    @Autowired private DocumentRepository documentRepository;
    @Autowired private FileStorageService fileStorageService;

    private final JsonObject report = new JsonObject();
    private final List<String> checks = Collections.synchronizedList(new ArrayList<>());
    private final List<JsonObject> checkItems = Collections.synchronizedList(new ArrayList<>());
    private Path local;
    private HttpServer server;
    private int port;

    @BeforeAll
    void setUp() throws Exception {
        local = EvalSupport.localRoot();
        purgeAllDocuments();
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        Path urlDir = local.resolve("corpus/synthetic/url");
        server.createContext("/", exchange -> serveFixture(exchange, urlDir));
        server.start();
        port = server.getAddress().getPort();
    }

    @AfterAll
    void tearDown() throws Exception {
        if (server != null) {
            server.stop(0);
        }
        purgeAllDocuments();
        report.addProperty("suite", "management");
        report.addProperty("generatedAt", EvalSupport.nowIso());
        report.add("checks", EvalSupport.toObjectArray(checkItems));
        StringBuilder md = new StringBuilder("# Knowledge-base management evaluation (C1-C4 + API)\n\n");
        md.append("Generated: ").append(EvalSupport.nowIso()).append("\n\n");
        md.append("| check | result | detail |\n|---|---|---|\n");
        for (JsonObject c : checkItems) {
            md.append("| ").append(EvalSupport.escapeMd(EvalSupport.str(c, "name", "")))
                    .append(" | ").append(c.get("passed").getAsBoolean() ? "PASS" : "FAIL")
                    .append(" | ").append(EvalSupport.escapeMd(EvalSupport.str(c, "detail", "")))
                    .append(" |\n");
        }
        EvalSupport.writeReport("management", report, md.toString());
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

    private void check(String name, boolean condition, String detail) {
        JsonObject item = new JsonObject();
        item.addProperty("name", name);
        item.addProperty("passed", condition);
        item.addProperty("detail", detail == null ? "" : detail);
        checkItems.add(item);
        checks.add(name + ": " + (condition ? "PASS" : "FAIL") + (detail == null ? "" : " - " + detail));
        if (!condition) {
            fail(name + ": " + detail);
        }
    }

    // ------------------------------------------------------------------ HTTP helpers

    private JsonObject getJson(String url) throws Exception {
        MvcResult res = mockMvc.perform(get(url)).andExpect(status().isOk()).andReturn();
        return JsonParser.parseString(res.getResponse().getContentAsString(StandardCharsets.UTF_8)).getAsJsonObject();
    }

    private JsonObject sendJson(String method, String url, Object body) throws Exception {
        MockHttpServletRequestBuilder builder = switch (method) {
            case "POST" -> post(url);
            case "PATCH" -> patch(url);
            case "PUT" -> put(url);
            case "DELETE" -> delete(url);
            default -> throw new IllegalArgumentException(method);
        };
        if (body != null) {
            builder.contentType(MediaType.APPLICATION_JSON).content(EvalSupport.GSON.toJson(body));
        }
        MvcResult res = mockMvc.perform(builder).andExpect(status().is2xxSuccessful()).andReturn();
        String text = res.getResponse().getContentAsString(StandardCharsets.UTF_8);
        return text.isBlank() ? new JsonObject() : JsonParser.parseString(text).getAsJsonObject();
    }

    private JsonObject uploadAsync(String fileName, byte[] bytes) throws Exception {
        MockMultipartFile file = new MockMultipartFile("file", fileName, "application/octet-stream", bytes);
        MvcResult res = mockMvc.perform(multipart("/api/documents/upload-async").file(file))
                .andExpect(status().isOk()).andReturn();
        return JsonParser.parseString(res.getResponse().getContentAsString(StandardCharsets.UTF_8)).getAsJsonObject();
    }

    private JsonObject uploadAsync(String fileName, String content) throws Exception {
        return uploadAsync(fileName, content.getBytes(StandardCharsets.UTF_8));
    }

    private JsonObject waitTerminal(String docId, long timeoutMs) throws Exception {
        long deadline = System.currentTimeMillis() + timeoutMs;
        JsonObject last = null;
        while (System.currentTimeMillis() < deadline) {
            last = getJson("/api/documents/" + docId + "/status");
            if (!"processing".equals(EvalSupport.str(last, "status", ""))) {
                return last;
            }
            Thread.sleep(100);
        }
        fail("Timeout waiting for doc " + docId + ", last=" + last);
        return last;
    }

    private byte[] fixture(String rel) throws IOException {
        Path path = local.resolve(rel);
        assertTrue(Files.exists(path), "missing fixture " + path);
        return Files.readAllBytes(path);
    }

    private JsonObject searchJson(String query) throws Exception {
        MvcResult res = mockMvc.perform(get("/api/documents/search").param("q", query))
                .andExpect(status().isOk()).andReturn();
        return JsonParser.parseString(res.getResponse().getContentAsString(StandardCharsets.UTF_8)).getAsJsonObject();
    }

    private JsonObject tree() throws Exception {
        return getJson("/api/knowledge/tree");
    }

    private List<JsonObject> allDocs() throws Exception {
        List<JsonObject> out = new ArrayList<>();
        JsonArray arr = getJson("/api/knowledge/tree").getAsJsonArray("rootDocuments");
        for (JsonElement e : arr) {
            out.add(e.getAsJsonObject());
        }
        JsonArray folders = getJson("/api/knowledge/tree").getAsJsonArray("folders");
        for (JsonElement f : folders) {
            for (JsonElement d : f.getAsJsonObject().getAsJsonArray("documents")) {
                out.add(d.getAsJsonObject());
            }
        }
        return out;
    }

    private JsonObject findFolders(String folderId) throws Exception {
        for (JsonElement f : tree().getAsJsonArray("folders")) {
            if (folderId.equals(EvalSupport.str(f.getAsJsonObject(), "id", ""))) {
                return f.getAsJsonObject();
            }
        }
        return null;
    }

    private JsonObject findDocInTree(String docId) throws Exception {
        for (JsonObject d : allDocs()) {
            if (docId.equals(EvalSupport.str(d, "id", ""))) {
                return d;
            }
        }
        return null;
    }

    // ------------------------------------------------------------------ C1

    @Test
    @Order(1)
    void c1FolderAndDocumentOrganizationAndBatchOperations() throws Exception {
        JsonObject folderA = sendJson("POST", "/api/folders", Map.of("name", "项目资料"));
        String folderAId = EvalSupport.str(folderA, "id", "");
        check("C1 create folder", !folderAId.isBlank(), "id=" + folderAId);
        JsonObject folderB = sendJson("POST", "/api/folders", Map.of("name", "归档资料"));
        String folderBId = EvalSupport.str(folderB, "id", "");
        check("C1 create second folder", !folderBId.isBlank(), "id=" + folderBId);

        JsonObject r1 = sendJson("PATCH", "/api/folders/" + folderAId, Map.of("name", "项目资料-已重命名"));
        check("C1 rename folder", "项目资料-已重命名".equals(EvalSupport.str(r1, "name", "")),
                EvalSupport.str(r1, "name", ""));
        sendJson("PATCH", "/api/folders/" + folderBId, Map.of("position", 0));
        JsonArray folders = tree().getAsJsonArray("folders");
        check("C1 reorder folder", folders.size() >= 2
                        && folderBId.equals(EvalSupport.str(folders.get(0).getAsJsonObject(), "id", "")),
                folders.toString());

        // upload two docs into folder A
        String tag = String.valueOf(System.nanoTime());
        MockMultipartFile f1 = new MockMultipartFile("file", "规划文档-" + tag + ".md", "text/markdown",
                ("# 规划文档\n\n年度规划内容 A-1 唯一标记 " + tag).getBytes(StandardCharsets.UTF_8));
        JsonObject up1 = JsonParser.parseString(mockMvc.perform(multipart("/api/documents/upload-async")
                        .file(f1).param("folderId", folderAId))
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8))
                .getAsJsonObject();
        JsonObject up2 = parseUpload(uploadAsync("执行文档-" + tag + ".md",
                "# 执行文档\n\n执行内容 B-1 唯一标记 " + tag));
        String id1 = EvalSupport.str(up1, "id", "");
        String id2 = EvalSupport.str(up2, "id", "");
        // uploadAsync helper doesn't pass folder; move doc2 into folderA via location API
        sendJson("PUT", "/api/documents/" + id2 + "/location", Map.of("folderId", folderAId, "position", 0));
        waitTerminal(id1, 20_000);
        waitTerminal(id2, 20_000);

        // rename doc
        JsonObject renamed = sendJson("PATCH", "/api/documents/" + id1, Map.of("name", "规划文档-重命名.md"));
        check("C1 rename document", "规划文档-重命名.md".equals(EvalSupport.str(renamed, "name", "")),
                EvalSupport.str(renamed, "name", ""));

        // move doc1 to root
        sendJson("PUT", "/api/documents/" + id1 + "/location", Map.of("folderId", "", "position", 0));
        JsonObject treeAfterMove = tree();
        boolean doc1AtRoot = false;
        for (JsonElement e : treeAfterMove.getAsJsonArray("rootDocuments")) {
            if (id1.equals(EvalSupport.str(e.getAsJsonObject(), "id", ""))) {
                doc1AtRoot = true;
            }
        }
        check("C1 move document to root", doc1AtRoot, "folderId=" + EvalSupport.str(findDocInTree(id1), "folderId", ""));

        // copy doc2 to folder B
        JsonObject copied = sendJson("POST", "/api/documents/" + id2 + "/copy",
                Map.of("folderId", folderBId, "position", 0));
        String copyId = EvalSupport.str(copied, "id", "");
        check("C1 copy document to another folder", !copyId.isBlank() && !copyId.equals(id2)
                        && folderBId.equals(EvalSupport.str(copied, "folderId", "")),
                "copyId=" + copyId + ", folderId=" + EvalSupport.str(copied, "folderId", ""));
        JsonObject copyInTree = findDocInTree(copyId);
        check("C1 copied document is unindexed and recoverable",
                copyInTree != null && copyInTree.get("chunkCount").getAsInt() == 0,
                "copy=" + copyInTree);

        // batch move docs to folder B
        JsonObject moved = sendJson("POST", "/api/documents/batch-move",
                Map.of("docIds", List.of(id1, copyId, id2), "folderId", folderBId));
        check("C1 batch move documents", moved.get("moved").getAsInt() >= 3, moved.toString());
        JsonObject folderBAfter = findFolders(folderBId);
        Set<String> bDocIds = new HashSet<>();
        for (JsonElement d : folderBAfter.getAsJsonArray("documents")) {
            bDocIds.add(EvalSupport.str(d.getAsJsonObject(), "id", ""));
        }
        check("C1 batch moved docs located in target folder",
                bDocIds.contains(id1) && bDocIds.contains(copyId) && bDocIds.contains(id2),
                "folderB docs=" + bDocIds);

        // batch reindex: copy becomes indexed, others already indexed
        JsonObject reindexed = sendJson("POST", "/api/documents/batch-reindex",
                Map.of("docIds", List.of(copyId, id1)));
        check("C1 batch reindex accepted", !reindexed.getAsJsonArray("started").isEmpty(), reindexed.toString());
        JsonObject copyFinal = waitTerminal(copyId, 20_000);
        check("C1 batch reindex indexes copied document",
                "indexed".equals(EvalSupport.str(copyFinal, "status", ""))
                        && copyFinal.get("chunkCount").getAsInt() > 0,
                copyFinal.toString());

        // batch delete
        JsonObject deleted = sendJson("POST", "/api/documents/batch-delete",
                Map.of("docIds", List.of(id1, copyId, id2)));
        check("C1 batch delete documents",
                deleted.get("deleted").getAsInt() == 3 && deleted.getAsJsonArray("failedDocuments").isEmpty(),
                deleted.toString());
        check("C1 batch delete removes docs from tree",
                findDocInTree(id1) == null && findDocInTree(id2) == null && findDocInTree(copyId) == null,
                "all removed");

        // delete folder (with a document inside) cascades
        JsonObject up3 = uploadAsync("待删除文件夹文档-" + tag + ".md", "# 待删除\n\n内容 " + tag);
        String id3 = EvalSupport.str(up3, "id", "");
        sendJson("PUT", "/api/documents/" + id3 + "/location", Map.of("folderId", folderAId, "position", 0));
        waitTerminal(id3, 20_000);
        JsonObject folderDeleted = sendJson("DELETE", "/api/folders/" + folderAId, null);
        check("C1 delete folder removes contained docs",
                folderDeleted.get("deletedDocuments").getAsInt() == 1
                        && findFolders(folderAId) == null && findDocInTree(id3) == null,
                folderDeleted.toString());
        sendJson("DELETE", "/api/folders/" + folderBId, null);
    }

    private JsonObject parseUpload(JsonObject upload) {
        return upload;
    }

    // ------------------------------------------------------------------ C2

    @Test
    @Order(2)
    void c2MetadataSearchAndRetry() throws Exception {
        String tag = String.valueOf(System.nanoTime());
        JsonObject accepted = uploadAsync("检索验证文档-" + tag + ".md",
                "# 检索验证文档\n\n蓝鲸计划专项预算为 128 万元，负责人王敏。\n\n" + "补充内容用于形成多个切片。".repeat(40));
        String titleDocId = EvalSupport.str(accepted, "id", "");
        check("C2 upload returns processing metadata",
                "processing".equals(EvalSupport.str(accepted, "status", ""))
                        && accepted.has("stage") && accepted.has("progress"),
                accepted.toString());
        JsonObject finalStatus = waitTerminal(titleDocId, 20_000);
        check("C2 status endpoint exposes index metadata",
                "indexed".equals(EvalSupport.str(finalStatus, "status", ""))
                        && finalStatus.get("chunkCount").getAsInt() > 0
                        && finalStatus.has("fileSize") && finalStatus.get("fileSize").getAsLong() > 0
                        && !EvalSupport.str(finalStatus, "uploadTime", "").isBlank()
                        && !EvalSupport.str(finalStatus, "source", "").isBlank(),
                finalStatus.toString());

        // content search with snippet
        JsonObject contentSearch = searchJson("蓝鲸计划");
        JsonObject contentHit = null;
        for (JsonElement e : contentSearch.getAsJsonArray("results")) {
            if (titleDocId.equals(EvalSupport.str(e.getAsJsonObject(), "docId", ""))) {
                contentHit = e.getAsJsonObject();
                break;
            }
        }
        check("C2 content search finds document with snippet",
                contentHit != null && "content".equals(EvalSupport.str(contentHit, "matchedIn", ""))
                        && EvalSupport.str(contentHit, "snippet", "").contains("蓝鲸计划"),
                contentHit == null ? "no hit" : contentHit.toString());

        // title hit ranks before content hit
        JsonObject titleDoc = uploadAsync("蓝鲸计划说明-" + tag + ".md", "# 蓝鲸计划说明\n\n这是一份标题命中测试文档。");
        String titleHitId = EvalSupport.str(titleDoc, "id", "");
        waitTerminal(titleHitId, 20_000);
        JsonObject titleSearch = searchJson("蓝鲸计划");
        JsonArray results = titleSearch.getAsJsonArray("results");
        check("C2 title hit ranks before content hits",
                results.size() >= 2
                        && titleHitId.equals(EvalSupport.str(results.get(0).getAsJsonObject(), "docId", ""))
                        && "title".equals(EvalSupport.str(results.get(0).getAsJsonObject(), "matchedIn", "")),
                results.toString());
        JsonObject wildcard = searchJson("%");
        check("C2 search escapes LIKE wildcards", wildcard.get("total").getAsInt() == 0, wildcard.toString());

        // failed state metadata + retry
        JsonObject bad = uploadAsync("失败原因验证-" + tag + ".pdf", "corrupted pdf bytes");
        String badId = EvalSupport.str(bad, "id", "");
        JsonObject badFinal = waitTerminal(badId, 20_000);
        check("C2 failed document exposes status and reason",
                "failed".equals(EvalSupport.str(badFinal, "status", ""))
                        && !EvalSupport.str(badFinal, "error", "").isBlank(),
                badFinal.toString());
        sendJson("POST", "/api/documents/" + badId + "/reindex-async", null);
        JsonObject badRetry = waitTerminal(badId, 20_000);
        check("C2 failed document can be retried via API", "failed".equals(EvalSupport.str(badRetry, "status", "")),
                EvalSupport.str(badRetry, "error", ""));
        sendJson("DELETE", "/api/documents/" + badId, null);
        sendJson("DELETE", "/api/documents/" + titleDocId, null);
        sendJson("DELETE", "/api/documents/" + titleHitId, null);
    }

    // ------------------------------------------------------------------ C3

    @Test
    @Order(3)
    void c3ImportEntryProgressAndDuplicateHandling() throws Exception {
        String tag = String.valueOf(System.nanoTime());
        byte[] textPdf = fixture("corpus/perf/text-15.pdf");
        JsonObject accepted = uploadAsync("progress-" + tag + ".pdf", textPdf);
        String docId = EvalSupport.str(accepted, "id", "");
        check("C3 upload-async enters processing queue", "processing".equals(EvalSupport.str(accepted, "status", "")),
                accepted.toString());
        Set<String> observedStages = new LinkedHashSet<>();
        Set<Integer> observedProgress = new LinkedHashSet<>();
        JsonObject last = accepted;
        long deadline = System.currentTimeMillis() + 30_000;
        while (System.currentTimeMillis() < deadline) {
            last = getJson("/api/documents/" + docId + "/status");
            String stage = EvalSupport.str(last, "stage", "");
            if (!stage.isBlank()) {
                observedStages.add(stage);
            }
            if (last.has("progress") && !last.get("progress").isJsonNull()) {
                observedProgress.add(last.get("progress").getAsInt());
            }
            if (!"processing".equals(EvalSupport.str(last, "status", ""))) {
                break;
            }
            Thread.sleep(20);
        }
        check("C3 processing status exposes stage/progress and completes",
                "indexed".equals(EvalSupport.str(last, "status", ""))
                        && observedStages.contains("done")
                        && observedProgress.contains(100),
                "stages=" + observedStages + ", progress=" + observedProgress);
        check("C3 final indexed doc has chunks", last.get("chunkCount").getAsInt() > 0, last.toString());

        // duplicate upload by content hash
        JsonObject duplicate = uploadAsync("progress-duplicate-" + tag + ".pdf", textPdf);
        check("C3 duplicate upload returns existing doc",
                duplicate.has("duplicate") && duplicate.get("duplicate").getAsBoolean()
                        && docId.equals(EvalSupport.str(duplicate, "id", "")),
                duplicate.toString());

        // URL import + duplicate + metadata
        String url = "http://127.0.0.1:" + port + "/wechat.html?mgmt=" + tag;
        JsonObject imported = sendJson("POST", "/api/documents/import-url", Map.of("url", url));
        String urlDocId = EvalSupport.str(imported, "id", "");
        check("C3 URL import returns document metadata",
                !urlDocId.isBlank() && url.equals(EvalSupport.str(imported, "importUrl", ""))
                        && !EvalSupport.str(imported, "importedAt", "").isBlank(),
                "id=" + urlDocId + ", url=" + EvalSupport.str(imported, "importUrl", ""));
        JsonObject urlDocInTree = findDocInTree(urlDocId);
        check("C3 URL document exposes source link and capture time in listing",
                urlDocInTree != null && url.equals(EvalSupport.str(urlDocInTree, "importUrl", ""))
                        && !EvalSupport.str(urlDocInTree, "importedAt", "").isBlank(),
                String.valueOf(urlDocInTree));
        JsonObject dupUrl = sendJson("POST", "/api/documents/import-url", Map.of("url", url));
        check("C3 duplicate URL import returns existing document",
                dupUrl.has("duplicate") && dupUrl.get("duplicate").getAsBoolean()
                        && urlDocId.equals(EvalSupport.str(dupUrl, "id", "")),
                dupUrl.toString());

        // unsupported format rejection (frontend validation is also covered by formats.ts)
        sendJson("DELETE", "/api/documents/" + docId, null);
        sendJson("DELETE", "/api/documents/" + urlDocId, null);
    }

    // ------------------------------------------------------------------ C4

    @Test
    @Order(4)
    void c4ChunkManagementAndPreviewCoverage() throws Exception {
        String tag = String.valueOf(System.nanoTime());
        // chunk ordering / edit / add / delete via HTTP
        String mdContent = "# 切片管理测试\n\n" + "切片管理测试段落内容，保持顺序与可编辑性。".repeat(30);
        JsonObject accepted = uploadAsync("切片管理-" + tag + ".md", mdContent);
        String docId = EvalSupport.str(accepted, "id", "");
        waitTerminal(docId, 20_000);
        JsonArray chunks = getJson("/api/documents/" + docId + "/chunks").getAsJsonArray("chunks");
        boolean ordered = chunks.size() > 1;
        for (int i = 0; i < chunks.size(); i++) {
            if (chunks.get(i).getAsJsonObject().get("chunkIndex").getAsInt() != i) {
                ordered = false;
            }
        }
        check("C4 chunks listed in order", ordered, "count=" + chunks.size());
        String firstId = chunks.get(0).getAsJsonObject().get("milvusId").getAsString();
        JsonObject edited = sendJson("PUT", "/api/documents/chunks/" + firstId,
                Map.of("text", "编辑后的切片正文 EDIT-MGMT-" + tag));
        String editedId = EvalSupport.str(edited, "milvusId", "");
        JsonArray chunks2 = getJson("/api/documents/" + docId + "/chunks").getAsJsonArray("chunks");
        check("C4 edit chunk keeps position and order",
                editedId.equals(chunks2.get(0).getAsJsonObject().get("milvusId").getAsString())
                        && chunks2.get(0).getAsJsonObject().get("chunkText").getAsString().contains("EDIT-MGMT"),
                chunks2.get(0).toString());
        sendJson("POST", "/api/documents/" + docId + "/chunks", Map.of("text", "新增切片 ADD-MGMT-" + tag));
        JsonArray chunks3 = getJson("/api/documents/" + docId + "/chunks").getAsJsonArray("chunks");
        check("C4 add chunk appends at end",
                chunks3.size() == chunks2.size() + 1
                        && chunks3.get(chunks3.size() - 1).getAsJsonObject().get("chunkText").getAsString().contains("ADD-MGMT"),
                "size=" + chunks3.size());
        String addId = chunks3.get(chunks3.size() - 1).getAsJsonObject().get("milvusId").getAsString();
        sendJson("DELETE", "/api/documents/chunks/" + addId + "?docId=" + docId, null);
        JsonArray chunks4 = getJson("/api/documents/" + docId + "/chunks").getAsJsonArray("chunks");
        check("C4 delete chunk removes it", chunks4.size() == chunks3.size() - 1, "size=" + chunks4.size());
        sendJson("DELETE", "/api/documents/" + docId, null);

        // Preview + download coverage across entry formats
        Map<String, byte[]> fixtures = new LinkedHashMap<>();
        fixtures.put("preview-" + tag + ".md", ("# 预览文档\n\n预览内容 " + tag).getBytes(StandardCharsets.UTF_8));
        fixtures.put("preview-" + tag + ".pdf", fixture("corpus/real/pdf_text/pdf_text-01.pdf"));
        fixtures.put("preview-" + tag + ".docx", fixture("corpus/synthetic/docx/docx-01.docx"));
        fixtures.put("preview-" + tag + ".xlsx", fixture("corpus/synthetic/xlsx/xlsx-01.xlsx"));
        fixtures.put("preview-" + tag + ".pptx", fixture("corpus/synthetic/pptx/pptx-01.pptx"));
        fixtures.put("preview-" + tag + ".png", fixture("corpus/synthetic/image/invoice-01.png"));

        Map<String, String> uploadedIds = new LinkedHashMap<>();
        for (var entry : fixtures.entrySet()) {
            JsonObject up = uploadAsync(entry.getKey(), entry.getValue());
            String id = EvalSupport.str(up, "id", "");
            JsonObject fin = waitTerminal(id, 60_000);
            uploadedIds.put(entry.getKey().substring(entry.getKey().lastIndexOf('.') + 1), id);
            check("C4 format " + entry.getKey().substring(entry.getKey().lastIndexOf('.') + 1)
                            + " uploads and indexes",
                    "indexed".equals(EvalSupport.str(fin, "status", "")) && fin.get("chunkCount").getAsInt() > 0,
                    fin.toString());
        }
        // URL imported markdown
        JsonObject imported = sendJson("POST", "/api/documents/import-url",
                Map.of("url", "http://127.0.0.1:" + port + "/blog-code.html?mgmt=" + tag));
        uploadedIds.put("url-md", EvalSupport.str(imported, "id", ""));

        for (var entry : uploadedIds.entrySet()) {
            String fmt = entry.getKey();
            String id = entry.getValue();
            MvcResult preview = mockMvc.perform(get("/api/documents/" + id + "/preview"))
                    .andExpect(status().isOk()).andReturn();
            byte[] previewBytes = preview.getResponse().getContentAsByteArray();
            MvcResult download = mockMvc.perform(get("/api/documents/" + id + "/download"))
                    .andExpect(status().isOk()).andReturn();
            byte[] downloadBytes = download.getResponse().getContentAsByteArray();
            check("C4 preview/download available for " + fmt,
                    previewBytes.length > 0 && downloadBytes.length > 0
                            && download.getResponse().getHeader("Content-Disposition") != null,
                    "preview=" + previewBytes.length + "B, download=" + downloadBytes.length + "B");
            if ("pdf".equals(fmt)) {
                check("C4 PDF preview media type",
                        String.valueOf(preview.getResponse().getContentType()).contains("application/pdf"),
                        String.valueOf(preview.getResponse().getContentType()));
            }
            sendJson("DELETE", "/api/documents/" + id, null);
        }
    }
}
