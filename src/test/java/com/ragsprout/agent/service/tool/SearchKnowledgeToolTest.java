package com.ragsprout.agent.service.tool;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.ragsprout.agent.model.SearchResult;
import com.ragsprout.agent.repository.DocumentRepository;
import com.ragsprout.agent.service.agent.SourceRegistry;
import com.ragsprout.agent.service.agent.ToolContext;
import com.ragsprout.agent.service.embedding.EmbeddingService;
import com.ragsprout.agent.service.retrieval.HybridSearchService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.Mock;
import org.mockito.MockitoAnnotations;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class SearchKnowledgeToolTest {

    @Mock
    private EmbeddingService embeddingService;
    @Mock
    private HybridSearchService hybridSearchService;
    @Mock
    private DocumentRepository documentRepository;

    private SearchKnowledgeTool tool;

    @BeforeEach
    void setUp() {
        MockitoAnnotations.openMocks(this);
        tool = new SearchKnowledgeTool(new ToolRegistry(), embeddingService, hybridSearchService, documentRepository);
        when(embeddingService.embed(anyString())).thenReturn(new double[]{0.1, 0.2});
        when(documentRepository.findById("doc-1")).thenReturn(Map.of(
                "doc_id", "doc-1", "name", "新文档名.md", "upload_time", "2026-01-02 03:04:05"));
        when(documentRepository.findNameByDocId("doc-1")).thenReturn("新文档名.md");
    }

    private static SearchResult hit(String chunkId, String docId, String source, String content) {
        SearchResult result = new SearchResult();
        result.setChunkId(chunkId);
        result.setContent(content);
        result.setScore(0.85);
        result.setMetadata(Map.of("doc_id", docId, "source", source, "source_url", "/knowledge/" + docId + "/chunks"));
        return result;
    }

    private static JsonObject args(String json) {
        return JsonParser.parseString(json).getAsJsonObject();
    }

    @Test
    void defaultTopKIsFiveAndClampsToTen() {
        List<SearchResult> many = new ArrayList<>();
        for (int i = 0; i < 15; i++) {
            many.add(hit("c" + i, "doc-1", "旧名.md", "内容" + i));
        }
        when(hybridSearchService.hybridSearch(any(), anyString())).thenReturn(many);
        ToolContext context = new ToolContext("问题", List.of(), false, new SourceRegistry());

        JsonObject defaultResult = JsonParser.parseString(
                tool.execute(args("{\"query\":\"退货\"}"), context)).getAsJsonObject();
        assertEquals(5, defaultResult.getAsJsonArray("results").size());

        JsonObject bigResult = JsonParser.parseString(
                tool.execute(args("{\"query\":\"退货\",\"topK\":99}"), context)).getAsJsonObject();
        assertEquals(10, bigResult.getAsJsonArray("results").size());

        JsonObject smallResult = JsonParser.parseString(
                tool.execute(args("{\"query\":\"退货\",\"topK\":0}"), context)).getAsJsonObject();
        assertEquals(1, smallResult.getAsJsonArray("results").size());
    }

    @Test
    void returnsRawChunksWithRefIndexAndResolvedDocName() {
        when(hybridSearchService.hybridSearch(any(), eq("退货"))).thenReturn(List.of(
                hit("c1", "doc-1", "旧文件名.md", "退货政策内容"),
                hit("c1", "doc-1", "旧文件名.md", "重复切片")));
        SourceRegistry registry = new SourceRegistry();
        ToolContext context = new ToolContext("问题", List.of(), false, registry);

        JsonObject json = JsonParser.parseString(tool.execute(args("{\"query\":\"退货\"}"), context)).getAsJsonObject();
        JsonArray results = json.getAsJsonArray("results");
        assertEquals(1, results.size(), "duplicate chunk should be deduplicated");
        JsonObject item = results.get(0).getAsJsonObject();
        assertEquals(1, item.get("refIndex").getAsInt());
        assertEquals("doc-1", item.get("docId").getAsString());
        assertEquals("新文档名.md", item.get("docName").getAsString());
        assertEquals("c1", item.get("chunkId").getAsString());
        assertEquals("退货政策内容", item.get("content").getAsString());
        assertEquals("2026-01-02 03:04:05", item.get("uploadTime").getAsString());
        assertEquals("/knowledge/doc-1/chunks", item.get("sourceUrl").getAsString());
        assertEquals(1, registry.documentCount());
        assertEquals(1, registry.toChunks().size());
    }

    @Test
    void docIdsScopeFallsBackToGlobalWhenEmpty() {
        when(hybridSearchService.hybridSearch(any(), eq("退货"), eq("doc_id in [\"doc-1\"]")))
                .thenReturn(List.of());
        when(hybridSearchService.hybridSearch(any(), eq("退货")))
                .thenReturn(List.of(hit("c9", "doc-other", "全局.md", "全局内容")));
        when(documentRepository.findById("doc-other")).thenReturn(Map.of("doc_id", "doc-other", "name", "全局.md"));
        ToolContext context = new ToolContext("问题", List.of(), false, new SourceRegistry());

        JsonObject json = JsonParser.parseString(
                tool.execute(args("{\"query\":\"退货\",\"docIds\":[\"doc-1\"]}"), context)).getAsJsonObject();
        assertEquals(1, json.getAsJsonArray("results").size());
        assertEquals("doc-other", json.getAsJsonArray("results").get(0).getAsJsonObject().get("docId").getAsString());
        verify(hybridSearchService).hybridSearch(any(), eq("退货"), eq("doc_id in [\"doc-1\"]"));
        verify(hybridSearchService).hybridSearch(any(), eq("退货"));
    }

    @Test
    void contextDocIdsScopedFirstButInvalidIdsIgnored() {
        when(hybridSearchService.hybridSearch(any(), eq("附件"), eq("doc_id in [\"doc-1\"]")))
                .thenReturn(List.of(hit("c1", "doc-1", "文件.md", "附件内容")));
        ToolContext context = new ToolContext("问题", List.of("doc-1", "../evil\" or 1=1"), false, new SourceRegistry());

        JsonObject json = JsonParser.parseString(
                tool.execute(args("{\"query\":\"附件\"}"), context)).getAsJsonObject();
        assertEquals(1, json.getAsJsonArray("results").size());
        verify(hybridSearchService).hybridSearch(any(), eq("附件"), eq("doc_id in [\"doc-1\"]"));
    }

    @Test
    void invalidOnlyDocIdsDoNotBuildFilter() {
        when(hybridSearchService.hybridSearch(any(), eq("问题"))).thenReturn(List.of());
        ToolContext context = new ToolContext("问题", List.of("../evil\" or doc_id != \"x"), false, new SourceRegistry());
        tool.execute(args("{\"query\":\"问题\"}"), context);
        verify(hybridSearchService).hybridSearch(any(), eq("问题"));
        verify(hybridSearchService, never()).hybridSearch(any(), anyString(), anyString());
    }

    @Test
    void folderFilterUsesFolderDocumentsAndDoesNotFallbackGlobal() {
        when(documentRepository.findDocIdsByFolder("folder-1")).thenReturn(List.of("doc-1", "doc-2"));
        when(hybridSearchService.hybridSearch(any(), eq("制度"), eq("doc_id in [\"doc-1\", \"doc-2\"]")))
                .thenReturn(List.of());
        ToolContext context = new ToolContext("问题", List.of(), false, new SourceRegistry());

        JsonObject json = JsonParser.parseString(
                tool.execute(args("{\"query\":\"制度\",\"folderId\":\"folder-1\"}"), context)).getAsJsonObject();
        assertEquals(0, json.getAsJsonArray("results").size());
        verify(hybridSearchService).hybridSearch(any(), eq("制度"), eq("doc_id in [\"doc-1\", \"doc-2\"]"));
        verify(hybridSearchService, never()).hybridSearch(any(), eq("制度"));
    }

    @Test
    void unexpectedSseIgnoredWhenFolderEmpty() {
        when(documentRepository.findDocIdsByFolder("empty" )).thenReturn(List.of());
        ToolContext context = new ToolContext("问题", List.of(), false, new SourceRegistry());
        JsonObject json = JsonParser.parseString(
                tool.execute(args("{\"query\":\"制度\",\"folderId\":\"empty\"}"), context)).getAsJsonObject();
        assertEquals(0, json.getAsJsonArray("results").size());
        verifyNoInteractions(embeddingService, hybridSearchService);
    }

    @Test
    void missingOrBlankQueryReturnsError() {
        JsonObject error = JsonParser.parseString(tool.execute(new JsonObject(), null)).getAsJsonObject();
        assertTrue(error.has("error"));
        JsonObject blank = JsonParser.parseString(tool.execute(args("{\"query\":\"   \"}"), null)).getAsJsonObject();
        assertTrue(blank.has("error"));
    }

    @Test
    void embeddingFailureReturnsStructuredError() {
        when(embeddingService.embed(anyString())).thenThrow(new RuntimeException("embed down"));
        JsonObject error = JsonParser.parseString(tool.execute(args("{\"query\":\"x\"}"), null)).getAsJsonObject();
        assertTrue(error.get("error").getAsString().contains("知识库检索失败"));
    }

    @Test
    void invalidQueryTypeReturnsStructuredErrorInsteadOfThrowing() {
        JsonObject error = JsonParser.parseString(
                tool.execute(args("{\"query\":[\"x\"]}"), null)).getAsJsonObject();
        assertEquals("query 参数格式无效", error.get("error").getAsString());
        JsonObject folderError = JsonParser.parseString(
                tool.execute(args("{\"query\":\"x\",\"folderId\":{}}"), null)).getAsJsonObject();
        assertEquals("folderId 参数格式无效", folderError.get("error").getAsString());
    }

}
