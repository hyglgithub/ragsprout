package com.ragsprout.agent.service.tool;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.ragsprout.agent.repository.DocumentRepository;
import com.ragsprout.agent.service.agent.ToolContext;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.Mock;
import org.mockito.MockitoAnnotations;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class ListDocumentsToolTest {

    @Mock
    private DocumentRepository documentRepository;

    private ListDocumentsTool tool;

    @BeforeEach
    void setUp() {
        MockitoAnnotations.openMocks(this);
        tool = new ListDocumentsTool(new ToolRegistry(), documentRepository);
    }

    private static Map<String, Object> doc(String id, String name, String folder, int chunks, String status) {
        return Map.of("doc_id", id, "name", name, "folder_id", folder == null ? "" : folder,
                "chunk_count", chunks, "upload_time", "2026-01-01 00:00:00",
                "process_status", status == null ? "" : status, "file_path", "/tmp/x");
    }

    @Test
    void escapesLikeWildcardsInTitleQuery() {
        when(documentRepository.searchByName("100\\%\\_a"))
                .thenReturn(List.of(doc("d1", "进度 100%_a 报告", null, 3, "indexed")));
        JsonObject json = JsonParser.parseString(
                tool.execute(JsonParser.parseString("{\"query\":\"100%_a\"}").getAsJsonObject())).getAsJsonObject();
        verify(documentRepository).searchByName("100\\%\\_a");
        assertEquals(1, json.getAsJsonArray("documents").size());
        JsonObject item = json.getAsJsonArray("documents").get(0).getAsJsonObject();
        assertEquals("d1", item.get("id").getAsString());
        assertEquals("indexed", item.get("processStatus").getAsString());
        assertEquals(3, item.get("chunkCount").getAsInt());
    }

    @Test
    void listsFolderDocumentsWithoutQuery() {
        when(documentRepository.listByFolderOrdered("folder-1")).thenReturn(List.of(
                doc("d1", "a.pdf", "folder-1", 2, ""),
                doc("d2", "b.docx", "folder-1", 1, "processing")));
        JsonObject json = JsonParser.parseString(
                tool.execute(JsonParser.parseString("{\"folderId\":\"folder-1\"}").getAsJsonObject())).getAsJsonObject();
        assertEquals(2, json.getAsJsonArray("documents").size());
        assertEquals("pdf", json.getAsJsonArray("documents").get(0).getAsJsonObject().get("kind").getAsString());
        assertEquals("indexed", json.getAsJsonArray("documents").get(0).getAsJsonObject().get("processStatus").getAsString());
        assertEquals("processing", json.getAsJsonArray("documents").get(1).getAsJsonObject().get("processStatus").getAsString());
    }

    @Test
    void queryResultsAreFilteredByFolderAndLimited() {
        when(documentRepository.searchByName("报告")).thenReturn(List.of(
                doc("d1", "报告1", "folder-1", 1, "indexed"),
                doc("d2", "报告2", "folder-2", 1, "indexed"),
                doc("d3", "报告3", "folder-1", 1, "indexed")));
        JsonObject json = JsonParser.parseString(
                tool.execute(JsonParser.parseString("{\"query\":\"报告\",\"folderId\":\"folder-1\",\"limit\":1}").getAsJsonObject())).getAsJsonObject();
        assertEquals(1, json.getAsJsonArray("documents").size());
        assertEquals("d1", json.getAsJsonArray("documents").get(0).getAsJsonObject().get("id").getAsString());
    }

    @Test
    void listsAllDocumentsWhenNoFilters() {
        when(documentRepository.findAll()).thenReturn(List.of(
                doc("d1", "a.txt", null, 1, "indexed")));
        JsonObject json = JsonParser.parseString(tool.execute(new JsonObject(), null)).getAsJsonObject();
        assertEquals(1, json.getAsJsonArray("documents").size());
    }

    @Test
    void limitIsClampedAndRepositoryErrorReturnsStructuredError() {
        when(documentRepository.findAll()).thenThrow(new RuntimeException("db down"));
        JsonObject error = JsonParser.parseString(
                tool.execute(JsonParser.parseString("{\"limit\":999}").getAsJsonObject())).getAsJsonObject();
        assertTrue(error.get("error").getAsString().contains("列出文档失败"));

        DocumentRepository okRepository = mock(DocumentRepository.class);
        when(okRepository.findAll()).thenReturn(List.of(doc("d1", "a.txt", null, 1, "indexed"),
                doc("d2", "b.txt", null, 1, "indexed")));
        ListDocumentsTool tool2 = new ListDocumentsTool(new ToolRegistry(), okRepository);
        JsonObject json = JsonParser.parseString(
                tool2.execute(JsonParser.parseString("{\"limit\":1}").getAsJsonObject(), new ToolContext("q", List.of(), false, null))).getAsJsonObject();
        assertEquals(1, json.getAsJsonArray("documents").size());
    }

    @Test
    void defaultLimitIs20AndMaxLimitIs50() {
        java.util.ArrayList<Map<String, Object>> many = new java.util.ArrayList<>();
        for (int i = 0; i < 60; i++) {
            many.add(doc("d" + i, "doc" + i + ".txt", null, 1, "indexed"));
        }
        DocumentRepository repository = mock(DocumentRepository.class);
        when(repository.findAll()).thenReturn(many);
        ListDocumentsTool tool = new ListDocumentsTool(new ToolRegistry(), repository);

        JsonObject defaultJson = JsonParser.parseString(tool.execute(new JsonObject(), null)).getAsJsonObject();
        assertEquals(20, defaultJson.getAsJsonArray("documents").size());
        assertEquals(60, defaultJson.get("total").getAsInt());

        JsonObject maxJson = JsonParser.parseString(
                tool.execute(JsonParser.parseString("{\"limit\":999}").getAsJsonObject(), null)).getAsJsonObject();
        assertEquals(50, maxJson.getAsJsonArray("documents").size());
        assertEquals(60, maxJson.get("total").getAsInt());
    }

    @Test
    void invalidArgumentTypesReturnStructuredError() {
        JsonObject error = JsonParser.parseString(
                tool.execute(JsonParser.parseString("{\"query\":{\"bad\":1}}").getAsJsonObject(), null))
                .getAsJsonObject();
        assertTrue(error.has("error"));
        assertEquals("参数格式无效", error.get("error").getAsString());
    }

    @Test
    void queryFolderTotalCountsOnlyFilteredRows() {
        when(documentRepository.searchByName("报告")).thenReturn(List.of(
                doc("d1", "报告1", "folder-1", 1, "indexed"),
                doc("d2", "报告2", "folder-2", 1, "indexed"),
                doc("d3", "报告3", "folder-1", 1, "indexed")));
        JsonObject json = JsonParser.parseString(tool.execute(
                JsonParser.parseString("{\"query\":\"报告\",\"folderId\":\"folder-1\",\"limit\":1}").getAsJsonObject(),
                null)).getAsJsonObject();
        assertEquals(1, json.getAsJsonArray("documents").size());
        assertEquals(2, json.get("total").getAsInt());
    }
}
